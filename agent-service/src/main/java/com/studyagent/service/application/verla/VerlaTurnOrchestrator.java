package com.studyagent.service.application.verla;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.studyagent.common.api.ApiCode;
import com.studyagent.common.analytics.AnalyticsEvents;
import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.common.exception.BusinessException;
import com.studyagent.common.verla.enums.OutputLanguage;
import com.studyagent.common.verla.enums.VerlaCommandAction;
import com.studyagent.common.verla.enums.VerlaSessionKind;
import com.studyagent.common.verla.envelope.VerlaCommandEnvelope;
import com.studyagent.common.verla.envelope.VerlaConversationRef;
import com.studyagent.common.verla.envelope.VerlaProducerInfo;
import com.studyagent.common.verla.envelope.VerlaSessionRef;
import com.studyagent.common.verla.envelope.VerlaTurnRef;
import com.studyagent.common.verla.util.VerlaCorrelationId;
import com.studyagent.service.application.MqOutboxService;
import com.studyagent.service.domain.mq.MqOutbox;
import com.studyagent.service.application.verla.entitlement.EffectiveEntitlements;
import com.studyagent.service.application.verla.entitlement.EntitlementService;
import com.studyagent.service.application.verla.dto.PlanConfirmResult;
import com.studyagent.service.application.verla.dto.SendMessageCommand;
import com.studyagent.service.application.verla.dto.SendMessageResult;
import com.studyagent.service.application.verla.dto.FileChatAnalysisState;
import com.studyagent.service.application.verla.dto.FileChatAnalysisStatus;
import com.studyagent.service.application.verla.dto.FileChatMessageMeta;
import com.studyagent.service.application.verla.dto.FileChatPanelState;
import com.studyagent.service.application.verla.notification.AssignmentCompletionNotificationEvent;
import com.studyagent.service.application.verla.quota.VerlaQuotaContext;
import com.studyagent.service.application.verla.quota.VerlaQuotaService;
import com.studyagent.service.domain.verla.FollowupEditUsage;
import com.studyagent.service.domain.verla.VerlaArtifact;
import com.studyagent.service.domain.verla.VerlaArtifactEditProposal;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.VerlaMessage;
import com.studyagent.service.domain.verla.VerlaSession;
import com.studyagent.service.domain.verla.VerlaTurn;
import com.studyagent.service.domain.verla.VerlaAttachment;
import com.studyagent.service.domain.verla.repo.VerlaArtifactRepository;
import com.studyagent.service.domain.verla.repo.VerlaArtifactEditProposalRepository;
import com.studyagent.service.domain.verla.repo.VerlaAttachmentRepository;
import com.studyagent.service.domain.verla.repo.VerlaConversationRepository;
import com.studyagent.service.domain.verla.repo.VerlaMessageRepository;
import com.studyagent.service.domain.verla.repo.VerlaSessionRepository;
import com.studyagent.service.domain.verla.repo.VerlaTurnRepository;
import com.studyagent.service.domain.verla.state.SessionEvent;
import com.studyagent.service.domain.verla.state.SessionStateMachine;
import com.studyagent.service.domain.verla.state.SessionStatus;
import com.studyagent.service.domain.verla.state.TurnEvent;
import com.studyagent.service.domain.verla.state.TurnStateMachine;
import com.studyagent.service.domain.verla.state.TurnStatus;
import com.studyagent.service.domain.verla.dispatch.AssignmentRunSlotReleasedEvent;
import com.studyagent.service.domain.verla.state.IntentLifecycle;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Verla 单轮交互编排器（PR-7 / PR-12 / PR-13）
 * <p>
 * 详见 docs/verla-Java侧MVP技术方案.md §7 / §9 / §11.2 / §11.3 / §11.5。
 * <ul>
 *     <li>{@link #onUserMessage(SendMessageCommand)} —— 用户消息入口（控制器调用）</li>
 *     <li>{@link #onPlanResolved(Long, String, Map, String)} —— Plan handler 调，PLAN_INTENT_RESOLVED</li>
 *     <li>{@link #onPlanNeedsClarify(Long, Map)} —— Plan handler 调，PLAN_NEEDS_CLARIFY</li>
 *     <li>{@link #onAgentStarted(Long)} / {@link #onAgentCompleted(Long, Map)} / {@link #onAgentFailed(Long, Map)} —— Agent handler 用</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VerlaTurnOrchestrator {

    private static final String PRODUCER_SERVICE = "java-agent-service";
    private static final String INSTANCE_ID = resolveHostname();
    private static final TypeReference<Map<String, Object>> MAP_STRING_OBJECT =
            new TypeReference<>() {};
    private static final TypeReference<List<Object>> LIST_OBJECT =
            new TypeReference<>() {};
    private static final int MAX_ASSISTANT_TEXT_CONTENT_CHARS = 32000;
    // assignment-chat assistant blocksJson 截断预算（task 1.5）。blocks_json 是 MySQL JSON 列，
    // 真实上限是 max_allowed_packet；这里取远低于它的预算，避免大行拖慢回放、撑爆包。
    private static final int MAX_BLOCKS_JSON_BYTES = 512 * 1024;
    private static final int MAX_HUNK_TEXT_CHARS = 8000;
    private static final String HUNK_TRUNCATED_TAIL =
            "\n\n[Truncated. Open the artifact to view the full change.]";
    private static final String GENERATED_ARTIFACT_READY_TEXT =
            "Assignment output is ready. Open the generated artifact to view the full result.";
    private static final String AGENT_WORKFORCE_ROLE = "agent_workforce";
    private static final String AGENT_WORKFORCE_COMPLETED_TEXT = "Verla agent team task finished";
    private static final String PLAN_CONFIRM_YES_TEXT = "Yes, please help me finish it.";
    private static final String PLAN_CONFIRM_NO_TEXT = "No, let’s keep chatting.";
    private static final String ASSIGNMENT_START_YES_TEXT = "Yes, let's complete the assignment.";
    private static final String ASSIGNMENT_START_NO_TEXT = "No，let’s keep chatting.";
    /** 交付语言锁定字段（snake_case 为 Java→Python 协议口径，camelCase 仅用于读取旧/混合客户端）。 */
    private static final String DELIVERABLE_LANGUAGE_KEY = "deliverable_language";
    private static final List<String> DELIVERABLE_LANGUAGE_KEYS =
            List.of(DELIVERABLE_LANGUAGE_KEY, "deliverableLanguage");
    /**
     * 命令 exchange，与 RabbitMQConfig.COMMAND_EXCHANGE / VerlaRabbitConfig.COMMAND_EXCHANGE 保持一致。
     */
    private static final String DEFAULT_COMMAND_EXCHANGE = "studyagent.command";
    /**
     * 并行派发时 init 结果不可用，true 是让 DU 正常开工的安全缺省，与原缺省行为一致。
     */
    private static final boolean DEFAULT_DU_USER_UNDERSTOOD = true;

    @Value("${verla.mq.command-exchange:" + DEFAULT_COMMAND_EXCHANGE + "}")
    private String commandExchange;

    private final VerlaConversationService conversationService;
    private final VerlaConversationRepository conversationRepository;
    private final VerlaTurnRepository turnRepository;
    private final VerlaSessionRepository sessionRepository;
    private final VerlaMessageRepository messageRepository;
    private final VerlaAttachmentRepository attachmentRepository;
    private final VerlaArtifactRepository artifactRepository;
    private final VerlaArtifactEditProposalRepository artifactEditProposalRepository;
    private final TurnStateMachine turnStateMachine;
    private final SessionStateMachine sessionStateMachine;
    private final MqOutboxService mqOutboxService;
    private final ObjectMapper objectMapper;
    /** V2 商业化额度门面（feature: task_create / ai_detection / humanizer）。 */
    private final VerlaQuotaService verlaQuotaService;
    private final EntitlementService entitlementService;
    private final HumanizerDetectionMatchService humanizerDetectionMatchService;
    private final ApplicationEventPublisher eventPublisher;
    private final AnalyticsService analyticsService;

    // ==========================================================
    // 1) 用户消息入口
    // ==========================================================

    /**
     * 用户提交消息入口（核心）。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult onUserMessage(SendMessageCommand cmd) {
        log.info("[Verla] onUserMessage received: convId={}, forceIntent='{}', text='{}'",
                cmd.getConversationId(), cmd.getForceIntent(),
                cmd.getText() == null ? null : cmd.getText().substring(0, Math.min(50, cmd.getText().length())));
        Optional<String> forced = parseForcedCapabilityIntent(cmd.getForceIntent());
        if (isRecoverableFirstSubmit(cmd)
                && (forced.isEmpty() || isAssignmentIntent(forced.get()))) {
            VerlaConversation locked = conversationRepository.findByIdForUpdate(cmd.getConversationId());
            if (locked == null || !cmd.getUserId().equals(locked.getUserId())) {
                throw new BusinessException(ApiCode.TASK_NOT_FOUND);
            }
            VerlaMessage accepted = messageRepository.findAssignmentFirstSubmit(
                    locked.getId(), cmd.getClientMessageId());
            if (accepted != null) {
                VerlaTurn turn = turnRepository.findById(accepted.getTurnId());
                return SendMessageResult.builder()
                        .userMessageId(accepted.getId())
                        .turnId(accepted.getTurnId())
                        .planSessionId(turn.getPlanSessionId())
                        .agentSessionId(forced.isPresent() ? turn.getAgentSessionId() : null)
                        .skipPlanReason(forced.isPresent() ? "forced_capability" : null)
                        .build();
            }
        }
        if (forced.isPresent()) {
            return onUserMessageForcedCapability(cmd, forced.get());
        }

        VerlaConversation conv = conversationService.loadWritable(cmd.getUserId(), cmd.getConversationId());

        VerlaMessage userMsg = insertUserMessagePlaceholder(conv.getId(), cmd);
        VerlaTurn turn = createTurn(conv.getId(), userMsg.getId());

        TurnStatus afterSubmit = turnStateMachine.next(TurnStatus.valueOf(turn.getStatus()), TurnEvent.SUBMIT);
        turn.setStatus(afterSubmit.name());
        turn.setUpdatedAt(LocalDateTime.now());
        turnRepository.save(turn);

        userMsg.setTurnId(turn.getId());
        messageRepository.save(userMsg);

        refreshConversationVersion(conv,
                conversationRepository.touchOnNewTurnAndGetVersion(conv.getId(), turn.getId()));

        // 前端显式指定 Agent 输出语言时持久化到 conversation 偏好，后续所有命令自动生效。
        if (cmd.getOutputLanguage() != null && !cmd.getOutputLanguage().isBlank()) {
            conversationService.setOutputLanguage(conv, cmd.getOutputLanguage());
        }

        VerlaSession planSession = spawnPlanSession(
                conv, turn, cmd.getText(), cmd.getAttachmentsJson(), cmd.isPlanConfirmRejected());

        turn.setPlanSessionId(planSession.getId());
        turn.setActiveSessionId(planSession.getId());
        turn.setUpdatedAt(LocalDateTime.now());
        turnRepository.save(turn);

        log.info("[Verla] onUserMessage 完成: convId={}, turnId={}, planSessionId={}",
                conv.getId(), turn.getId(), planSession.getId());

        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(userMsg.getId())
                .planSessionId(planSession.getId())
                .build();
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult startFileChat(String userId, Long conversationId, String objectId, String message) {
        if (objectId == null || objectId.isBlank()) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "objectId required");
        }
        if (message == null || message.isBlank()) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "message required");
        }

        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);
        VerlaAttachment attachment = attachmentRepository.findByObjectId(objectId);
        if (attachment == null || !conversationId.equals(attachment.getConversationId())) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "attachment");
        }

        VerlaMessage userMsg = insertFileChatUserMessagePlaceholder(conv.getId(), objectId, message);
        VerlaTurn turn = createTurn(conv.getId(), userMsg.getId());

        TurnStatus afterSkip = turnStateMachine.next(TurnStatus.valueOf(turn.getStatus()), TurnEvent.SKIP_PLAN);
        turn.setStatus(afterSkip.name());
        turn.setResolvedIntent("FILE_CHAT");
        turn.setResolvedSlotsJson(serializeJson(Map.of("objectId", objectId)));
        turn.setUpdatedAt(LocalDateTime.now());
        turnRepository.save(turn);

        userMsg.setTurnId(turn.getId());
        messageRepository.save(userMsg);

        refreshConversationVersion(conv,
                conversationRepository.touchOnNewTurnAndGetVersion(conv.getId(), turn.getId()));

        VerlaSession session = spawnFileChatSession(conv, turn, objectId, message);

        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(userMsg.getId())
                .agentSessionId(session.getId())
                .build();
    }

    /**
     * Chat With Assignment 入口：作业完成后用户在左栏对作业产物追问 / 修改。
     * <p>
     * 仿 {@link #startFileChat}，差异：
     * <ul>
     *   <li>用户消息打 {@code scene=ASSIGNMENT_CHAT} meta（隔离历史，左栏可见但不进主对话线程）；</li>
     *   <li>session kind = {@link VerlaSessionKind#ASSIGNMENT_CHAT}，SKIP_PLAN；</li>
     *   <li>{@code artifactUids} 为空时解析为本 conversation 最近一次 assignment 产物（见
     *       {@link #resolveDefaultArtifactUids}）。</li>
     * </ul>
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult startAssignmentChat(String userId, Long conversationId,
                                                 String message, List<String> artifactUids) {
        if (message == null || message.isBlank()) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "message required");
        }

        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);

        // 默认范围：未显式选文件时 = 本 conversation 最近一次 assignment 的全部产物。
        List<String> resolvedUids = (artifactUids == null || artifactUids.isEmpty())
                ? resolveDefaultArtifactUids(conv.getId())
                : artifactUids;

        VerlaMessage userMsg = insertAssignmentChatUserMessagePlaceholder(conv.getId(), message);
        VerlaTurn turn = createTurn(conv.getId(), userMsg.getId());

        TurnStatus afterSkip = turnStateMachine.next(TurnStatus.valueOf(turn.getStatus()), TurnEvent.SKIP_PLAN);
        turn.setStatus(afterSkip.name());
        turn.setResolvedIntent("ASSIGNMENT_CHAT");
        turn.setResolvedSlotsJson(serializeJson(Map.of("artifactUids", resolvedUids)));
        turn.setUpdatedAt(LocalDateTime.now());
        turnRepository.save(turn);

        userMsg.setTurnId(turn.getId());
        messageRepository.save(userMsg);

        refreshConversationVersion(conv,
                conversationRepository.touchOnNewTurnAndGetVersion(conv.getId(), turn.getId()));

        FollowupEditUsage usage = entitlementService.reserveFollowupEdit(
                userId, conv.getId(), userMsg.getId(), resolvedUids);
        VerlaSession session = spawnAssignmentChatSession(conv, turn, message, resolvedUids);
        entitlementService.bindFollowupEditSession(
                usage == null ? userMsg.getId() : usage.getUserMessageId(),
                session.getId());

        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(userMsg.getId())
                .agentSessionId(session.getId())
                .build();
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult cancelAssignmentChat(String userId, Long conversationId, Long sessionId) {
        if (sessionId == null) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "sessionId required");
        }
        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);
        VerlaSession session = sessionRepository.findByIdForUpdate(sessionId);
        if (session == null || !conversationId.equals(session.getConversationId())
                || !VerlaSessionKind.ASSIGNMENT_CHAT.name().equals(session.getKind())) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "assignment chat session");
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(session.getTurnId());
        if (turn == null || !conversationId.equals(turn.getConversationId())) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "assignment chat turn");
        }

        SessionStatus curSession = SessionStatus.valueOf(session.getStatus());
        if (curSession.isTerminal() || curSession == SessionStatus.CANCELLING) {
            return SendMessageResult.builder().turnId(turn.getId()).userMessageId(turn.getUserMessageId())
                    .agentSessionId(sessionId).build();
        }
        session.setStatus(sessionStateMachine.next(curSession, SessionEvent.USER_CANCEL).name());
        session.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(session);

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        if (!curTurn.isTerminal()) {
            turn.setStatus(turnStateMachine.next(curTurn, TurnEvent.USER_CANCEL).name());
            turn.setUpdatedAt(LocalDateTime.now());
            turnRepository.save(turn);
        }

        MqOutbox revoked = curSession == SessionStatus.DISPATCHING ? mqOutboxService.revokeUnpublished(sessionId) : null;
        if (revoked != null) {
            onUndeliveredCommand(revoked);
        } else {
            VerlaCommandEnvelope env = buildAssignmentChatCancelEnvelope(conv, turn, session);
            mqOutboxService.createVerlaCommand(env, commandExchange,
                    VerlaCommandAction.CMD_ASSIGNMENT_CHAT_CONTROL_CANCEL.getCode());
        }
        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(turn.getUserMessageId())
                .agentSessionId(session.getId())
                .build();
    }

    // ==========================================================
    // Simulation Chat（生成完成后的伴随教学对话）
    // ==========================================================

    private static final String SIMULATION_CHAT_INTENT = VerlaSessionKind.SIMULATION_CHAT.name();
    private static final String SIMULATION_CHAT_SCENE = "SIMULATION_CHAT";
    private static final int SIMULATION_CHAT_HISTORY_LIMIT = 12;

    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult startSimulationChat(String userId, Long conversationId, String message, String attachmentsJson) {
        if (message == null || message.isBlank()) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "message required");
        }
        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);
        VerlaArtifact artifact = latestSimulationArtifact(conversationId);
        if (artifact == null || !"READY".equalsIgnoreCase(artifact.getStatus())) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE, "simulation is not ready");
        }

        VerlaMessage userMsg = insertSimulationChatUserMessage(conversationId, message, attachmentsJson);
        VerlaTurn turn = createTurn(conversationId, userMsg.getId());
        TurnStatus afterSkip = turnStateMachine.next(TurnStatus.valueOf(turn.getStatus()), TurnEvent.SKIP_PLAN);
        turn.setStatus(afterSkip.name());
        turn.setResolvedIntent(SIMULATION_CHAT_INTENT);
        turn.setUpdatedAt(LocalDateTime.now());
        turnRepository.save(turn);

        userMsg.setTurnId(turn.getId());
        messageRepository.save(userMsg);
        refreshConversationVersion(conv,
                conversationRepository.touchOnNewTurnAndGetVersion(conv.getId(), turn.getId()));

        VerlaSession session = spawnSimulationChatSession(conv, turn, artifact, message, attachmentsJson, userMsg.getId());
        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(userMsg.getId())
                .agentSessionId(session.getId())
                .build();
    }

    private VerlaMessage insertSimulationChatUserMessage(
            Long conversationId, String text, String attachmentsJson) {
        VerlaMessage m = VerlaMessage.builder()
                .conversationId(conversationId)
                .turnId(0L)
                .role("user")
                .textContent(text)
                .attachmentsJson(
                        attachmentsJson == null || attachmentsJson.isBlank()
                                ? null
                                : attachmentsJson)
                .scene(SIMULATION_CHAT_SCENE)
                .metaJson(serializeJson(Map.of("scene", SIMULATION_CHAT_SCENE)))
                .createdAt(LocalDateTime.now())
                .build();
        return messageRepository.save(m);
    }

    private VerlaSession spawnSimulationChatSession(VerlaConversation conv, VerlaTurn turn,
                                                    VerlaArtifact artifact, String message,
                                                    String attachmentsJson,
                                                    Long userMessageId) {
        LocalDateTime now = LocalDateTime.now();
        VerlaSession s = VerlaSession.builder()
                .conversationId(conv.getId())
                .turnId(turn.getId())
                .kind(SIMULATION_CHAT_INTENT)
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(s);

        s.setCorrelationId(VerlaCorrelationId.of(s.getConversationId(), turn.getId(), s.getId()));
        s.setStatus(sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH).name());
        s.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(s);

        turn.setStatus(TurnStatus.RUNNING_AGENT.name());
        turn.setActiveSessionId(s.getId());
        turn.setAgentSessionId(s.getId());
        turn.setUpdatedAt(LocalDateTime.now());
        turn.setLastProgressAt(LocalDateTime.now());
        turnRepository.save(turn);

        VerlaCommandEnvelope env = buildSimulationChatEnvelope(
                conv, turn, s, artifact, message, attachmentsJson, userMessageId);
        mqOutboxService.createVerlaCommand(env, commandExchange,
                VerlaCommandAction.CMD_SIMULATION_CHAT.getCode());
        return s;
    }

    private VerlaCommandEnvelope buildSimulationChatEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                             VerlaSession session, VerlaArtifact artifact,
                                                             String message, String attachmentsJson,
                                                             Long userMessageId) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("message", message);
        if (attachmentsJson != null && !attachmentsJson.isBlank()) {
            payload.put("attachmentsJson", attachmentsJson);
        }
        payload.put("title", conv.getTitle());
        payload.put("history", buildSimulationChatHistory(conv.getId(), userMessageId));
        payload.put("artifactUid", artifact.getArtifactUid());
        payload.put("contentRef", artifact.getContentRef());
        payload.put("summary", artifact.getSummary());
        payload.put("labBrief", readArtifactLabBrief(artifact));
        // The tutor reads the complete page source as its ground truth. Prefer the
        // inline copy; when the artifact lives in OSS the Python side downloads it
        // through contentRef instead.
        if (artifact.getBodyOrRef() != null && !artifact.getBodyOrRef().isBlank()) {
            payload.put("html", artifact.getBodyOrRef());
        }
        payload.put("outputLanguage", resolveOutputLanguage(conv));
        return baseEnvelope(VerlaCommandAction.CMD_SIMULATION_CHAT, conv, turn, session)
                .payload(payload)
                .build();
    }

    private List<Map<String, Object>> buildSimulationChatHistory(Long conversationId, Long excludeMessageId) {
        List<VerlaMessage> recent = messageRepository.findByCursor(conversationId, null, 30);
        List<Map<String, Object>> picked = new ArrayList<>();
        for (VerlaMessage m : recent) {
            if (m.getId() != null && m.getId().equals(excludeMessageId)) {
                continue;
            }
            String role = m.getRole();
            if (!"user".equals(role) && !"assistant".equals(role)) {
                continue;
            }
            String content = m.getTextContent();
            if (content == null || content.isBlank()) {
                continue;
            }
            picked.add(Map.of("role", role, "content", content.trim()));
        }
        Collections.reverse(picked);
        if (picked.size() > SIMULATION_CHAT_HISTORY_LIMIT) {
            return picked.subList(picked.size() - SIMULATION_CHAT_HISTORY_LIMIT, picked.size());
        }
        return picked;
    }

    private Object readArtifactLabBrief(VerlaArtifact artifact) {
        if (artifact == null || artifact.getMetaJson() == null || artifact.getMetaJson().isBlank()) {
            return null;
        }
        try {
            Map<String, Object> meta = objectMapper.readValue(artifact.getMetaJson(), MAP_STRING_OBJECT);
            return meta.get("labBrief");
        } catch (Exception e) {
            log.warn("[Verla/simulationChat] labBrief parse failed: {}", e.getMessage());
            return null;
        }
    }

    private VerlaArtifact latestSimulationArtifact(Long conversationId) {
        List<VerlaArtifact> artifacts = artifactRepository.findByConversation(conversationId);
        return artifacts.stream()
                .filter(a -> "simulation_html".equalsIgnoreCase(a.getKind()))
                .max(Comparator.comparing(a -> a.getUpdatedAt() == null
                        ? LocalDateTime.MIN : a.getUpdatedAt()))
                .orElse(null);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onSimulationChatDelta(Long agentSessionId, Map<String, Object> payload) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());
        if (turn == null || TurnStatus.valueOf(turn.getStatus()) != TurnStatus.RUNNING_AGENT) {
            return;
        }
        String text = payload == null || payload.get("text") == null
                ? "" : String.valueOf(payload.get("text")).strip();
        if (text.isEmpty()) {
            return;
        }
        VerlaMessage existing = messageRepository.findByTurnRoleScene(
                turn.getId(), "assistant", SIMULATION_CHAT_SCENE);
        if (existing == null) {
            messageRepository.save(VerlaMessage.builder()
                    .conversationId(turn.getConversationId())
                    .turnId(turn.getId())
                    .role("assistant")
                    .sourceSessionId(agentSessionId)
                    .textContent(text)
                    .scene(SIMULATION_CHAT_SCENE)
                    .metaJson(serializeJson(Map.of(
                            "scene", SIMULATION_CHAT_SCENE, "streaming", true)))
                    .createdAt(LocalDateTime.now())
                    .build());
            return;
        }
        // Keep the reasoning trace gathered before the answer started.
        Map<String, Object> meta = readMetaMap(existing.getMetaJson());
        meta.put("scene", SIMULATION_CHAT_SCENE);
        meta.put("streaming", true);
        meta.remove("thinkingStreaming");
        existing.setTextContent(text);
        existing.setMetaJson(serializeJson(meta));
        messageRepository.save(existing);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onSimulationChatThinkingDelta(Long agentSessionId, Map<String, Object> payload) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());
        if (turn == null || TurnStatus.valueOf(turn.getStatus()) != TurnStatus.RUNNING_AGENT) {
            return;
        }
        String thinking = payload == null || payload.get("text") == null
                ? "" : String.valueOf(payload.get("text")).strip();
        if (thinking.isEmpty()) {
            return;
        }
        VerlaMessage existing = messageRepository.findByTurnRoleScene(
                turn.getId(), "assistant", SIMULATION_CHAT_SCENE);
        if (existing == null) {
            messageRepository.save(VerlaMessage.builder()
                    .conversationId(turn.getConversationId())
                    .turnId(turn.getId())
                    .role("assistant")
                    .sourceSessionId(agentSessionId)
                    .textContent("")
                    .scene(SIMULATION_CHAT_SCENE)
                    .metaJson(serializeJson(Map.of(
                            "scene", SIMULATION_CHAT_SCENE,
                            "streaming", true,
                            "thinking", thinking,
                            "thinkingStreaming", true)))
                    .createdAt(LocalDateTime.now())
                    .build());
            return;
        }
        Map<String, Object> meta = readMetaMap(existing.getMetaJson());
        meta.put("scene", SIMULATION_CHAT_SCENE);
        meta.put("streaming", true);
        meta.put("thinking", thinking);
        meta.put("thinkingStreaming", true);
        existing.setMetaJson(serializeJson(meta));
        messageRepository.save(existing);
    }

    private Map<String, Object> readMetaMap(String metaJson) {
        if (metaJson == null || metaJson.isBlank()) {
            return new HashMap<>();
        }
        try {
            return new HashMap<>(objectMapper.readValue(metaJson, MAP_STRING_OBJECT));
        } catch (Exception e) {
            return new HashMap<>();
        }
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onSimulationChatCompleted(Long agentSessionId, Map<String, Object> result) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());
        Map<String, Object> safeResult = result == null ? Map.of() : result;

        SessionStatus curSess = SessionStatus.valueOf(s.getStatus());
        if (!curSess.isTerminal()) {
            s.setStatus(sessionStateMachine.next(curSess, SessionEvent.AGENT_COMPLETED).name());
            s.setEndedAt(LocalDateTime.now());
            s.setUpdatedAt(LocalDateTime.now());
            s.setResultJson(serializeJson(safeResult));
            sessionRepository.save(s);
        }

        if (turn != null && TurnStatus.valueOf(turn.getStatus()) == TurnStatus.RUNNING_AGENT) {
            turn.setStatus(turnStateMachine.next(TurnStatus.RUNNING_AGENT, TurnEvent.AGENT_OK).name());
            turn.setEndedAt(LocalDateTime.now());
            turn.setUpdatedAt(LocalDateTime.now());
            turn.setLastProgressAt(LocalDateTime.now());
            turnRepository.save(turn);
        }

        String reply = safeResult.get("reply") == null ? "" : String.valueOf(safeResult.get("reply")).trim();
        String thinking = safeResult.get("thinking") == null
                ? "" : String.valueOf(safeResult.get("thinking")).trim();
        if (turn != null && !reply.isBlank()) {
            VerlaMessage existing = messageRepository.findByTurnRoleScene(
                    turn.getId(), "assistant", SIMULATION_CHAT_SCENE);
            if (existing != null) {
                // Streaming deltas already created the row; finalize its text so
                // the UI stops treating it as partial.
                Map<String, Object> meta = readMetaMap(existing.getMetaJson());
                meta.remove("streaming");
                meta.remove("thinkingStreaming");
                if (!thinking.isEmpty()) {
                    meta.put("thinking", thinking);
                }
                existing.setTextContent(reply);
                existing.setMetaJson(serializeJson(meta));
                messageRepository.save(existing);
            } else {
                Map<String, Object> meta = new HashMap<>();
                meta.put("scene", SIMULATION_CHAT_SCENE);
                if (!thinking.isEmpty()) {
                    meta.put("thinking", thinking);
                }
                messageRepository.save(VerlaMessage.builder()
                        .conversationId(turn.getConversationId())
                        .turnId(turn.getId())
                        .role("assistant")
                        .sourceSessionId(agentSessionId)
                        .textContent(reply)
                        .scene(SIMULATION_CHAT_SCENE)
                        .metaJson(serializeJson(meta))
                        .createdAt(LocalDateTime.now())
                        .build());
            }
        }
        if (turn != null) {
            conversationRepository.incrementVersion(turn.getConversationId());
        }
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onSimulationChatFailed(Long agentSessionId, Map<String, Object> errorBlock) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());
        SessionStatus curSess = SessionStatus.valueOf(s.getStatus());
        if (!curSess.isTerminal()) {
            s.setStatus(sessionStateMachine.next(curSess, SessionEvent.AGENT_FAILED).name());
            s.setEndedAt(LocalDateTime.now());
            s.setUpdatedAt(LocalDateTime.now());
            s.setErrorJson(serializeJson(errorBlock == null ? Map.of() : errorBlock));
            sessionRepository.save(s);
        }
        if (turn != null && TurnStatus.valueOf(turn.getStatus()) == TurnStatus.RUNNING_AGENT) {
            turn.setStatus(turnStateMachine.next(TurnStatus.RUNNING_AGENT, TurnEvent.AGENT_FAIL).name());
            turn.setEndedAt(LocalDateTime.now());
            turn.setUpdatedAt(LocalDateTime.now());
            turnRepository.save(turn);
            conversationRepository.incrementVersion(turn.getConversationId());
            // A failed turn may have streamed partial answer/thinking; clear the
            // live flags so the UI stops showing a perpetual stream.
            VerlaMessage existing = messageRepository.findByTurnRoleScene(
                    turn.getId(), "assistant", SIMULATION_CHAT_SCENE);
            if (existing != null) {
                Map<String, Object> meta = readMetaMap(existing.getMetaJson());
                boolean changed = meta.remove("streaming") != null;
                changed |= meta.remove("thinkingStreaming") != null;
                if (changed) {
                    existing.setMetaJson(serializeJson(meta));
                    messageRepository.save(existing);
                }
            }
        }
    }

    // ==========================================================
    // Video Tutor（交互式白板教学）
    // ==========================================================

    /**
     * 每轮随命令下发的历史双预算：条数 + UTF-8 字节。见 design.md §4.3。
     * <p>
     * 单条超预算时 <b>continue 跳过</b>而不是 break —— break 会把最近几轮整段丢掉，
     * 而最近的对话恰恰最要紧。
     */
    private static final int VIDEO_TUTOR_HISTORY_MAX_ITEMS = 40;
    private static final int VIDEO_TUTOR_HISTORY_MAX_BYTES = 24 * 1024;
    private static final String VIDEO_TUTOR_INTENT = VerlaSessionKind.VIDEO_TUTOR.name();

    /**
     * 发起一轮白板教学。
     * <p>
     * {@code message} 允许为空：第一轮学生还没说话，Python 侧会回落成固定开场指令，
     * 保证外发给模型的序列仍然是 {@code [system, user]}。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult startVideoTutorTurn(
            String userId, Long conversationId, String message, String outputLanguage,
            boolean soundEnabled) {
        return startVideoTutorTurn(userId, conversationId, message, outputLanguage,
                soundEnabled, null, false);
    }

    /**
     * 带教学讲法的一轮。{@code teachingStyle} 缺省/未知由 Python 回落 guided；
     * {@code styleChanged} 仅在学生刚切讲法的下一轮为 true。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult startVideoTutorTurn(
            String userId, Long conversationId, String message, String outputLanguage,
            boolean soundEnabled, String teachingStyle, boolean styleChanged) {
        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);
        String text = message == null ? "" : message.trim();

        // 先锁会话行，再做守卫：守卫读的是"有没有未终态的 turn"，不串行化的话
        // 两个同时到达的请求会同时读到"没有"、双双放行，后写完的那轮静默覆盖前一轮的板书
        conversationRepository.findByIdForUpdate(conv.getId());
        requireNoRunningVideoTutorTurn(conv.getId());

        // 授课语言：走仓库既有的 setOutputLanguage（归一化 ISO 别名 + merge 写回 workspace_json）。
        // 不要试图通过创建接口的 workspace 字段传 —— 控制器把 Map 做成了 String.valueOf，
        // 存进去的不是合法 JSON，读的时候会被当空处理。
        if (outputLanguage != null && !outputLanguage.isBlank()) {
            conversationService.setOutputLanguage(conv, outputLanguage);
        }

        VerlaMessage userMsg = insertVideoTutorUserMessage(conv.getId(), text);
        VerlaTurn turn = createTurn(conv.getId(), userMsg.getId());

        TurnStatus afterSkip = turnStateMachine.next(TurnStatus.valueOf(turn.getStatus()), TurnEvent.SKIP_PLAN);
        turn.setStatus(afterSkip.name());
        turn.setResolvedIntent(VIDEO_TUTOR_INTENT);
        turn.setUpdatedAt(LocalDateTime.now());
        turnRepository.save(turn);

        userMsg.setTurnId(turn.getId());
        messageRepository.save(userMsg);

        refreshConversationVersion(conv,
                conversationRepository.touchOnNewTurnAndGetVersion(conv.getId(), turn.getId()));

        VerlaSession session = spawnVideoTutorSession(conv, turn, text, userMsg.getId(), soundEnabled,
                teachingStyle, styleChanged);
        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(userMsg.getId())
                .agentSessionId(session.getId())
                .build();
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult cancelVideoTutorTurn(String userId, Long conversationId, Long sessionId) {
        if (sessionId == null) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "sessionId required");
        }
        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);
        VerlaSession session = sessionRepository.findByIdForUpdate(sessionId);
        if (session == null || !conversationId.equals(session.getConversationId())
                || !VIDEO_TUTOR_INTENT.equals(session.getKind())) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "video tutor session");
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(session.getTurnId());
        if (turn == null || !conversationId.equals(turn.getConversationId())) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "video tutor turn");
        }

        SessionStatus curSession = SessionStatus.valueOf(session.getStatus());
        if (curSession.isTerminal()) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE, "video tutor session already terminal");
        }
        session.setStatus(sessionStateMachine.next(curSession, SessionEvent.USER_CANCEL).name());
        session.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(session);

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        if (!curTurn.isTerminal()) {
            turn.setStatus(turnStateMachine.next(curTurn, TurnEvent.USER_CANCEL).name());
            turn.setUpdatedAt(LocalDateTime.now());
            turnRepository.save(turn);
        }

        VerlaCommandEnvelope env = baseEnvelope(
                VerlaCommandAction.CMD_VIDEO_TUTOR_CHAT_CONTROL_CANCEL, conv, turn, session)
                .payload(new HashMap<>(Map.of("sessionId", session.getId(), "turnId", turn.getId())))
                .build();
        mqOutboxService.createVerlaCommand(env, commandExchange,
                VerlaCommandAction.CMD_VIDEO_TUTOR_CHAT_CONTROL_CANCEL.getCode());

        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(turn.getUserMessageId())
                .agentSessionId(session.getId())
                .build();
    }

    /**
     * 白板队列<b>不吃</b> {@code x-single-active-consumer}（见 {@code VerlaRabbitConfig#buildVerlaParallelQueue}），
     * 所以同一 conversation 上的两轮可以被不同 worker 同时执行。
     * <p>
     * 这不会崩，但会<b>静默丢板书</b>：两轮都基于各自下发时刻的 board 快照做 reduce，
     * 写完的那一行 artifact 覆盖前一轮 —— 症状只是"少了半轮的内容"，不报错。
     * 前端 composer 在终态前锁输入是第一道防线，这里是第二道（防重放 / 双开标签页）。
     */
    private void requireNoRunningVideoTutorTurn(Long conversationId) {
        for (VerlaTurn recent : turnRepository.findRecentByConversation(conversationId, 5)) {
            if (!VIDEO_TUTOR_INTENT.equals(recent.getResolvedIntent())) {
                continue;
            }
            TurnStatus status = TurnStatus.valueOf(recent.getStatus());
            if (!status.isTerminal()) {
                // ⚠️ 不要用 new BusinessException(ApiCode.X, "自定义文案")：那会命中
                // (ApiCode, Object... formatArgs) 重载，文案被 apiCode.formatEn() 吃掉，
                // 到前端只剩 "Illegal state"。可操作的信息走 data 带出去。
                log.warn("[Verla/videoTutor] 拒绝并发 turn：conversationId={} 仍有未终态 turn={} status={}",
                        conversationId, recent.getId(), status);
                throw BusinessException.withData(ApiCode.ILLEGAL_STATE, Map.of(
                        "reason", "VIDEO_TUTOR_TURN_RUNNING",
                        "runningTurnId", recent.getId()));
            }
        }
    }

    private VerlaMessage insertVideoTutorUserMessage(Long conversationId, String text) {
        VerlaMessage m = VerlaMessage.builder()
                .conversationId(conversationId)
                .turnId(0L)
                .role("user")
                .textContent(text)
                .metaJson(VerlaFileChatMetadataHelper.writeMessageMeta(
                        FileChatMessageMeta.builder()
                                .scene(VIDEO_TUTOR_INTENT)
                                .build()))
                .createdAt(LocalDateTime.now())
                .build();
        return messageRepository.save(m);
    }

    /**
     * 每轮新建 session（与 assignment chat 同一理由）：event_seq 的保序作用域是 session，
     * 复用 session 会让新一轮的 seq 从旧游标接着算，一旦丢帧就会<b>永久卡住</b>该会话后续所有事件。
     * <p>
     * {@code featureCode} 留 NULL —— v1 不接额度/计费（不动 {@code FeatureCode} 枚举），
     * 该列可空。⚠️ 连带要验：额度拦截器 / SKU 弹窗链不能因为 feature 未知而误报。
     */
    private VerlaSession spawnVideoTutorSession(VerlaConversation conv, VerlaTurn turn,
                                                String message, Long userMessageId,
                                                boolean soundEnabled, String teachingStyle,
                                                boolean styleChanged) {
        LocalDateTime now = LocalDateTime.now();
        VerlaSession s = VerlaSession.builder()
                .conversationId(conv.getId())
                .turnId(turn.getId())
                .kind(VIDEO_TUTOR_INTENT)
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(s);

        s.setCorrelationId(VerlaCorrelationId.of(s.getConversationId(), turn.getId(), s.getId()));
        s.setStatus(sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH).name());
        s.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(s);

        turn.setStatus(TurnStatus.RUNNING_AGENT.name());
        turn.setActiveSessionId(s.getId());
        turn.setAgentSessionId(s.getId());
        turn.setUpdatedAt(LocalDateTime.now());
        turn.setLastProgressAt(LocalDateTime.now());
        turnRepository.save(turn);

        VerlaCommandEnvelope env = buildVideoTutorEnvelope(conv, turn, s, message, userMessageId,
                soundEnabled, teachingStyle, styleChanged);
        mqOutboxService.createVerlaCommand(env, commandExchange,
                VerlaCommandAction.CMD_VIDEO_TUTOR_CHAT.getCode());
        return s;
    }

    /**
     * 上下文一律<b>内联随命令下发</b>，不给 Python 留 {@code contextRef} 回拉。
     * <p>
     * 与 assignment chat 走 contextRef 的约定不同，理由是刻意的：白板对首帧延迟敏感
     * （目标 P95 &lt; 800ms），回拉会在第一个 step 之前多插一次内部 RPC 往返；
     * 而 payload 已被 history 双预算限死在 24KB 量级，不会像全文材料那样失控。
     * Python 因此完全不持有会话状态。
     */
    private VerlaCommandEnvelope buildVideoTutorEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                         VerlaSession session, String message,
                                                         Long userMessageId, boolean soundEnabled,
                                                         String teachingStyle, boolean styleChanged) {
        Map<String, Object> boardContext = readBoardContext(conv.getId());
        Map<String, Object> payload = new HashMap<>();
        payload.put("message", message);
        payload.put("topic", conv.getTitle());
        payload.put("history", buildVideoTutorHistory(conv.getId(), userMessageId));
        payload.put("board", boardContext.get("board"));
        payload.put("refSeq", boardContext.get("refSeq"));
        payload.put("boardVersion", boardContext.get("boardVersion"));
        // A4 页计划（含当前页）；旧 artifact 没有 pages 时 Python 退回 board 单页。
        payload.put("pages", boardContext.get("pages"));
        payload.put("pageIndex", boardContext.get("pageIndex"));
        payload.put("outputLanguage", resolveOutputLanguage(conv));
        // 学生这一轮要不要听语音。Python 只在 true 时才发起合成 ——
        // 关掉 = 零请求、零成本（学生可能在图书馆，也可能是流量敏感场景）。
        payload.put("soundEnabled", soundEnabled);
        // 讲法每轮都带（Python 无状态）；未知值由 Python 归一化回落 guided。
        String style = teachingStyle == null ? "" : teachingStyle.trim();
        if (!style.isEmpty()) {
            payload.put("teachingStyle", style);
        }
        payload.put("styleChanged", styleChanged);

        return baseEnvelope(VerlaCommandAction.CMD_VIDEO_TUTOR_CHAT, conv, turn, session)
                .payload(payload)
                .build();
    }

    /**
     * 读会话级单行白板 artifact：树本体 + {@code meta_json.refSeq} 计数器 + version。
     * <p>
     * 解析委托 {@link VideoTutorBoardStore}（uid 拼法与 meta 结构的唯一真相）：
     * 引用号计数器必须随 board 一起续上、<b>不能从 0 重来</b>，否则陈旧的 {@code of:"b3"}
     * 会指向擦黑板后新写的无关条目。
     */
    private Map<String, Object> readBoardContext(Long conversationId) {
        VideoTutorBoardStore.BoardState state = VideoTutorBoardStore.parse(
                artifactRepository.findByUid(VideoTutorBoardStore.uid(conversationId)),
                conversationId,
                objectMapper);
        return Map.of(
                "board", state.board(),
                "refSeq", state.refSeq(),
                "boardVersion", state.boardVersion(),
                "pages", state.pages(),
                "pageIndex", state.pageIndex());
    }

    /**
     * 历史（旧→新）：<b>排除本轮刚插入的那条 user 消息</b> —— 它就是 payload 的 {@code message}，
     * 再进 history 会让模型看到自己问题的两份。
     */
    private List<Map<String, Object>> buildVideoTutorHistory(Long conversationId, Long excludeMessageId) {
        List<VerlaMessage> recent = messageRepository.findVideoTutorByCursor(conversationId, null,
                VIDEO_TUTOR_HISTORY_MAX_ITEMS + 1);
        List<Map<String, Object>> picked = new ArrayList<>();
        int usedBytes = 0;
        for (VerlaMessage m : recent) {
            if (picked.size() >= VIDEO_TUTOR_HISTORY_MAX_ITEMS) {
                break;
            }
            if (m.getId() != null && m.getId().equals(excludeMessageId)) {
                continue;
            }
            String content = historyContent(m);
            if (content.isEmpty()) {
                continue;
            }
            int cost = content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 1;
            if (usedBytes + cost > VIDEO_TUTOR_HISTORY_MAX_BYTES) {
                continue;   // 不是 break：跳过大的一条，仍要把更新的轮次带上
            }
            usedBytes += cost;
            picked.add(Map.of("role", m.getRole() == null ? "user" : m.getRole(), "content", content));
        }
        // 游标查询是 id DESC，翻转正序后才是"旧 → 新"
        java.util.Collections.reverse(picked);
        return picked;
    }

    /**
     * 历史里一条消息的正文（模型可见的那份）。
     * <p>
     * assistant 轮<b>优先取 {@code meta_json.summary}</b> —— 老师这轮"我说了什么／写了什么／问了什么"。
     * 只看 {@code text_content} 的话，历史里每条"老师："都只剩最后那句提问
     * （气泡与历史用途不同：气泡要干净，历史要完整）。
     */
    private String historyContent(VerlaMessage m) {
        String summary = readMessageSummary(m.getMetaJson());
        if (summary != null && !summary.isBlank()) {
            return summary.trim();
        }
        return m.getTextContent() == null ? "" : m.getTextContent().trim();
    }

    /** 读 {@code meta_json.summary}；结构不对/没有就返回 null，绝不抛。 */
    private String readMessageSummary(String metaJson) {
        if (metaJson == null || metaJson.isBlank()) {
            return null;
        }
        try {
            Object summary = objectMapper.readValue(metaJson, Map.class).get("summary");
            return summary == null ? null : String.valueOf(summary);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 运维控制台：取消进行中的 assignment run（主执行链路）。
     * <p>
     * 与 {@link #cancelAssignmentChat} 不同，这里不做用户归属校验（调用方
     * {@code AssignmentRunDispatchAdminController} 已 assertAdmin），仅按 sessionId 定位。
     * session/turn 经 USER_CANCEL 进入 CANCELLING，并下发 {@code cmd.agent.control.cancel}；
     * Python 侧检测到 cancel 信号后回 AGENT_CANCELLED，由 {@link #onAgentCancelled} 收尾为 CANCELLED。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void cancelAssignmentRun(Long sessionId) {
        if (sessionId == null) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "sessionId required");
        }
        VerlaSession session = sessionRepository.findByIdForUpdate(sessionId);
        if (session == null
                || !(VerlaSessionKind.ASSIGNMENT.name().equals(session.getKind())
                || VerlaSessionKind.SIMULATION.name().equals(session.getKind())
                || VerlaSessionKind.NOTE.name().equals(session.getKind()))) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "assignment, simulation, or note run session");
        }

        SessionStatus curSession = SessionStatus.valueOf(session.getStatus());
        if (curSession.isTerminal() || curSession == SessionStatus.CANCELLING) return;

        VerlaTurn turn = turnRepository.findByIdForUpdate(session.getTurnId());
        if (turn == null) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "assignment run turn");
        }
        VerlaConversation conv = conversationRepository.findById(session.getConversationId());

        session.setStatus(sessionStateMachine.next(curSession, SessionEvent.USER_CANCEL).name());
        session.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(session);

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        if (curTurn == TurnStatus.CREATED) {
            curTurn = turnStateMachine.next(curTurn, TurnEvent.SKIP_PLAN);
        }
        if (!curTurn.isTerminal()) {
            turn.setStatus(turnStateMachine.next(curTurn, TurnEvent.USER_CANCEL).name());
            turn.setUpdatedAt(LocalDateTime.now());
            turnRepository.save(turn);
        }

        if (curSession == SessionStatus.DISPATCHING) {
            MqOutbox revoked = mqOutboxService.revokeUnpublished(sessionId);
            if (revoked != null) {
                onUndeliveredCommand(revoked);
                return;
            }
        }
        VerlaCommandAction cancelAction;
        if (VerlaSessionKind.SIMULATION.name().equals(session.getKind())) {
            cancelAction = VerlaCommandAction.CMD_SIMULATION_CONTROL_CANCEL;
        } else if (VerlaSessionKind.NOTE.name().equals(session.getKind())) {
            cancelAction = VerlaCommandAction.CMD_NOTE_GENERATE_CONTROL_CANCEL;
        } else {
            cancelAction = VerlaCommandAction.CMD_AGENT_CANCEL;
        }
        VerlaCommandEnvelope env = buildAgentRunCancelEnvelope(conv, turn, session, cancelAction);
        mqOutboxService.createVerlaCommand(env, commandExchange, cancelAction.getCode());
        log.info("[admin/assignment-run-dispatch] cancel published session={} turn={} action={}",
                session.getId(), turn.getId(), cancelAction.getCode());
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult retryAssignmentChat(String userId, Long conversationId, Long turnId) {
        if (turnId == null) {
            throw new BusinessException(ApiCode.PARAM_ERROR, "turnId required");
        }
        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);
        VerlaTurn turn = turnRepository.findByIdForUpdate(turnId);
        if (turn == null || !conversationId.equals(turn.getConversationId())) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND, "assignment chat turn");
        }
        VerlaMessage userMessage = messageRepository.findById(turn.getUserMessageId());
        if (userMessage == null || userMessage.getTextContent() == null
                || userMessage.getTextContent().isBlank()) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE, "assignment chat message missing");
        }

        Map<String, Object> slots = parseSlotsJson(turn.getResolvedSlotsJson());
        List<String> artifactUids = extractStringList(slots.get("artifactUids"));
        entitlementService.reserveFollowupEdit(
                userId, conv.getId(), turn.getUserMessageId(), artifactUids);
        VerlaSession session = spawnAssignmentChatSession(
                conv, turn, userMessage.getTextContent(), artifactUids);
        entitlementService.bindFollowupEditSession(turn.getUserMessageId(), session.getId());

        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(turn.getUserMessageId())
                .agentSessionId(session.getId())
                .skipPlanReason("assignment_chat_retry")
                .build();
    }

    /**
     * 解析 Chat With Assignment 的默认 artifact 集合：本 conversation 内
     * <b>最近一次 assignment 产物</b>（产物只由 assignment.run 产生，故取最大 sessionId 的那批）。
     * 不用整条 conversation 的全部 artifact，避免跨轮混入旧产物（设计 §4.1）。
     */
    private List<String> resolveDefaultArtifactUids(Long conversationId) {
        List<VerlaArtifact> all = artifactRepository.findByConversation(conversationId);
        if (all == null || all.isEmpty()) {
            return List.of();
        }
        Long latestSessionId = all.stream()
                .map(VerlaArtifact::getSessionId)
                .filter(java.util.Objects::nonNull)
                .max(Long::compareTo)
                .orElse(null);
        if (latestSessionId == null) {
            return List.of();
        }
        return artifactRepository.findBySession(latestSessionId).stream()
                .map(VerlaArtifact::getArtifactUid)
                .filter(uid -> uid != null && !uid.isBlank())
                .distinct()
                .collect(Collectors.toList());
    }

    /**
     * 跳过 Plan / 意图识别：前台已选定具体能力时直接派发 Py capability。
     */
    private SendMessageResult onUserMessageForcedCapability(SendMessageCommand cmd, String intent) {
        VerlaConversation conv = conversationService.loadWritable(cmd.getUserId(), cmd.getConversationId());
        // 前端显式指定 Agent 输出语言时持久化到 conversation 偏好，后续所有命令自动生效
        // （forced capability 与 onUserMessage 同入口，不能漏掉持久化，否则下游读 workspace_json 为空回退 english）。
        if (cmd.getOutputLanguage() != null && !cmd.getOutputLanguage().isBlank()) {
            conversationService.setOutputLanguage(conv, cmd.getOutputLanguage());
        }
        // 在创建新 turn 之前判断是否首轮：lastTurnId == null 说明此前无 turn
        boolean isFirstTurn = conv.getLastTurnId() == null;

        VerlaMessage userMsg = insertUserMessagePlaceholder(conv.getId(), cmd);
        VerlaTurn turn = createTurn(conv.getId(), userMsg.getId());

        TurnStatus afterSkip = turnStateMachine.next(TurnStatus.valueOf(turn.getStatus()), TurnEvent.SKIP_PLAN);
        turn.setStatus(afterSkip.name());
        turn.setResolvedIntent(intent);
        turn.setResolvedSlotsJson(serializeJson(Map.of()));
        turn.setUpdatedAt(LocalDateTime.now());
        turnRepository.save(turn);

        userMsg.setTurnId(turn.getId());
        messageRepository.save(userMsg);

        if (intent != null && !intent.isBlank()) {
            if (shouldOverwritePrimaryIntent(conv.getPrimaryIntent(), intent)) {
                conv.setPrimaryIntent(intent);
            }
            conv.setIntentLifecycle(IntentLifecycle.COMMITTED.getDbValue());
            conv.setUpdatedAt(LocalDateTime.now());
            conversationRepository.save(conv);
        }

        refreshConversationVersion(conv,
                conversationRepository.touchOnNewTurnAndGetVersion(conv.getId(), turn.getId()));
        refreshConversationVersion(conv,
                conversationRepository.incrementVersionAndGet(conv.getId()));

        // 第一轮对话生成会话标题（isFirstTurn 在创建 turn 之前通过 lastTurnId == null 判断，
        // 比依赖 turnCount 内存值更可靠）
        // Simulation Lab 是单轮、无标题任务；不要额外调一次标题模型。
        if (isFirstTurn && !"SIMULATION".equals(intent)) {
            spawnTaskNameSession(conv, turn, cmd.getText(), cmd.getAttachmentsJson());
        }

        VerlaSession agentSession;
        if (isAssignmentIntent(intent)) {
            agentSession = spawnAssignmentInitAndDeepUnderstanding(conv, turn, intent, Map.of());
        } else {
            VerlaCommandAction action = "AI_DETECTION".equals(intent)
                    ? VerlaCommandAction.CMD_DETECTION_RUN
                    : "SIMULATION".equals(intent)
                    ? VerlaCommandAction.CMD_SIMULATION_GENERATE
                    : VerlaCommandAction.CMD_HUMANIZER_RUN;
            agentSession = spawnCapabilitySession(
                    conv, turn, intent, Map.of(), action, cmd.getAttachmentsJson());
        }

        log.info("[Verla] forced capability intent={} convId={}, turnId={}, agentSessionId={}",
                intent, conv.getId(), turn.getId(), agentSession.getId());

        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(userMsg.getId())
                .planSessionId(null)
                .agentSessionId(agentSession.getId())
                .skipPlanReason("forced_capability")
                .build();
    }

    private Optional<String> parseForcedCapabilityIntent(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String n = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        if ("AI_DETECTION".equals(n)) {
            return Optional.of("AI_DETECTION");
        }
        if ("AI_HUMANIZER".equals(n)) {
            return Optional.of("AI_HUMANIZER");
        }
        if ("SIMULATION".equals(n)) {
            return Optional.of("SIMULATION");
        }
        if (isAssignmentIntent(n)) {
            return Optional.of("ASSIGNMENT");
        }
        throw new BusinessException(ApiCode.PARAM_ERROR,
                "forceIntent must be ASSIGNMENT, AI_DETECTION, AI_HUMANIZER or SIMULATION");
    }

    // ==========================================================
    // 2) Plan 阶段事件回调（PR-13）
    // ==========================================================

    /**
     * PLAN_INTENT_RESOLVED：plan session 完成 → turn 推进到 DISPATCHING → 派发 agent session。
     * <p>
     * 文档 §9 / §11.5：
     * <pre>
     * plan session → SUCCEEDED；
     * conv.primaryIntent 沉淀；
     * turn: PLANNING --PLAN_OK--> DISPATCHING；
     * · ASSIGNMENT：留在 DISPATCHING，等用户确认后再发 cmd.assignment.clarify stage_0；
     * · AI_DETECTION / AI_HUMANIZER / GENERAL_CHAT：只沉淀 intent，由 dashboard 询问用户确认后再跳转能力页；
     * </pre>
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void onPlanResolved(Long planSessionId, String intent, Map<String, Object> resolvedSlots,
                               String planAssistantContent) {
        VerlaSession planSession = sessionRepository.findByIdForUpdate(planSessionId);
        if (planSession == null) {
            log.warn("[Verla] onPlanResolved: plan session missing id={}", planSessionId);
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(planSession.getTurnId());
        VerlaConversation conv = conversationRepository.findById(turn.getConversationId());

        // 1) plan session 终态 SUCCEEDED（幂等：已经终态就不再变）
        SessionStatus curSess = SessionStatus.valueOf(planSession.getStatus());
        if (!curSess.isTerminal()) {
            SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_COMPLETED);
            planSession.setStatus(nextSess.name());
            planSession.setEndedAt(LocalDateTime.now());
            planSession.setUpdatedAt(LocalDateTime.now());
            planSession.setResultJson(buildPlanResultJson(intent, resolvedSlots));
            sessionRepository.save(planSession);
        }

        // 2) turn: PLANNING → DISPATCHING（PLAN_OK），如果已经在 DISPATCHING 之后则幂等忽略
        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        boolean planningJustFinished = (curTurn == TurnStatus.PLANNING);
        if (curTurn == TurnStatus.PLANNING) {
            TurnStatus nextTurn = turnStateMachine.next(curTurn, TurnEvent.PLAN_OK);
            turn.setStatus(nextTurn.name());
        } else if (curTurn.isTerminal()) {
            log.warn("[Verla] onPlanResolved: turn already terminal turnId={} status={}",
                    turn.getId(), curTurn);
            return;
        }
        turn.setResolvedIntent(intent);
        turn.setResolvedSlotsJson(serializeJson(resolvedSlots));
        turn.setUpdatedAt(LocalDateTime.now());
        turn.setLastProgressAt(LocalDateTime.now());
        turnRepository.save(turn);

        if (planningJustFinished && planAssistantContent != null && !planAssistantContent.isBlank()) {
            VerlaMessage assistant = VerlaMessage.builder()
                    .conversationId(turn.getConversationId())
                    .turnId(turn.getId())
                    .role("assistant")
                    .sourceSessionId(planSessionId)
                    .textContent(planAssistantContent)
                    .blocksJson(serializeJson(Map.of("phase", "plan_intent", "intent", intent)))
                    .createdAt(LocalDateTime.now())
                    .build();
            messageRepository.save(assistant);
        }

        // 3) 在 conversation 上沉淀 primaryIntent + intentLifecycle（待 Dashboard 确认）+ bump version
        if (conv != null && intent != null && !intent.isBlank()) {
            if (!intent.equals(conv.getPrimaryIntent())) {
                conv.setPrimaryIntent(intent);
            }
            conv.setIntentLifecycle(IntentLifecycle.AWAITING_USER_CONFIRMATION.getDbValue());
            conv.setUpdatedAt(LocalDateTime.now());
            conversationRepository.save(conv);
        }
        if (conv != null) {
            conversationRepository.incrementVersion(conv.getId());
        }

        if (!isAssignmentIntent(intent)) {
            if (curTurn == TurnStatus.PLANNING) {
                TurnStatus nextTurn = turnStateMachine.next(curTurn, TurnEvent.PLAN_COMPLETE);
                turn.setStatus(nextTurn.name());
                turn.setEndedAt(LocalDateTime.now());
                turn.setUpdatedAt(LocalDateTime.now());
                turnRepository.save(turn);
            }
            log.info("[Verla] plan resolved as routed intent={}, turnId={} → wait for frontend confirmation",
                    intent, turn.getId());
            return;
        }

        if (planningJustFinished) {
            log.info("[Verla] plan resolved as assignment, turnId={} waits for user confirmation",
                    turn.getId());
        }
    }

    /**
     * 用户在前端确认进入作业功能后，先从已解析的 assignment plan 派发 clarify stage_0 session。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult startAssignmentClarifyFromLatestPlan(String userId, Long conversationId) {
        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);
        VerlaTurn latest = turnRepository.findRecentByConversation(conversationId, 1)
                .stream().findFirst().orElse(null);
        if (latest == null) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND);
        }

        VerlaTurn turn = turnRepository.findByIdForUpdate(latest.getId());
        String intent = turn.getResolvedIntent();
        if (!isAssignmentIntent(intent)) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE,
                    "latest plan is not assignment intent");
        }
        if (turn.getAgentSessionId() != null) {
            return SendMessageResult.builder()
                    .turnId(turn.getId())
                    .userMessageId(turn.getUserMessageId())
                    .planSessionId(turn.getPlanSessionId())
                    .agentSessionId(turn.getAgentSessionId())
                    .skipPlanReason("assignment_clarify_already_started")
                    .build();
        }

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        if (curTurn != TurnStatus.DISPATCHING) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE,
                    "assignment plan is not ready to start clarify");
        }

        // task_name session 已在 onUserMessage → spawnPlanSession 中创建（首轮时 turnCount 内存旧值==0），
        // 此处无需重复 dispatch，否则第二个 session 的 userText 依赖 DB 查询，可能拿到空值。

        VerlaSession agentSession = spawnAssignmentInitAndDeepUnderstanding(
                conv,
                turn,
                intent,
                parseSlotsJson(turn.getResolvedSlotsJson()));
        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(turn.getUserMessageId())
                .planSessionId(turn.getPlanSessionId())
                .agentSessionId(agentSession.getId())
                .build();
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public PlanConfirmResult confirmLatestPlan(String userId, Long conversationId,
                                               boolean confirmed,
                                               String somethingElseText) {
        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);
        VerlaTurn latest = turnRepository.findRecentByConversation(conversationId, 1)
                .stream().findFirst().orElse(null);
        if (latest == null) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND);
        }

        VerlaTurn turn = turnRepository.findByIdForUpdate(latest.getId());
        String text = somethingElseText == null ? "" : somethingElseText.trim();

        if (!confirmed) {
            log.info("[Verla] start ");

            String rejectedText = text.isBlank() ? PLAN_CONFIRM_NO_TEXT : text;
            closePlanTurn(turn);
            SendMessageResult nextPlan = onUserMessage(SendMessageCommand.builder()
                    .conversationId(conversationId)
                    .userId(userId)
                    .text(rejectedText)
                    .planConfirmRejected(true)
                    .skipPlanIfPossible(false)
                    .build());
            return PlanConfirmResult.builder()
                    .success(true)
                    .nextStage("planning")
                    .redirectUrl(null)
                    .messageResult(nextPlan)
                    .build();
        }

        recordPlanConfirmationMessage(turn, "confirmed", PLAN_CONFIRM_YES_TEXT);
        markIntentCommittedOnConversation(conv);

        String intent = turn.getResolvedIntent();
        if (isAssignmentIntent(intent)) {
            return PlanConfirmResult.builder()
                    .success(true)
                    .nextStage("understanding")
                    .redirectUrl("/dashboard/create?type=assignment&stage=understanding"
                            + "&surface=understanding&stream=verla&cid=" + conversationId)
                    .messageResult(SendMessageResult.builder()
                            .turnId(turn.getId())
                            .userMessageId(turn.getUserMessageId())
                            .planSessionId(turn.getPlanSessionId())
                            .agentSessionId(turn.getAgentSessionId())
                            .skipPlanReason("assignment_understanding_pending")
                            .build())
                    .build();
        }

        if (isAiDetectionIntent(intent)) {
            return PlanConfirmResult.builder()
                    .success(true)
                    .nextStage("redirecting")
                    .redirectUrl("/dashboard/create?type=ai-detection&stream=verla&cid=" + conversationId)
                    .messageResult(SendMessageResult.builder()
                            .turnId(turn.getId())
                            .userMessageId(turn.getUserMessageId())
                            .planSessionId(turn.getPlanSessionId())
                            .agentSessionId(turn.getAgentSessionId())
                            .build())
                    .build();
        }

        if (isAiHumanizerIntent(intent)) {
            return PlanConfirmResult.builder()
                    .success(true)
                    .nextStage("redirecting")
                    .redirectUrl("/dashboard/create?type=humanizer&stream=verla&cid=" + conversationId)
                    .messageResult(SendMessageResult.builder()
                            .turnId(turn.getId())
                            .userMessageId(turn.getUserMessageId())
                            .planSessionId(turn.getPlanSessionId())
                            .agentSessionId(turn.getAgentSessionId())
                            .build())
                    .build();
        }

        return PlanConfirmResult.builder()
                .success(true)
                .nextStage("dashboard")
                .redirectUrl("/dashboard")
                .messageResult(SendMessageResult.builder()
                        .turnId(turn.getId())
                        .userMessageId(turn.getUserMessageId())
                        .planSessionId(turn.getPlanSessionId())
                        .agentSessionId(turn.getAgentSessionId())
                        .build())
                .build();
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult continueAssignmentClarify(String userId, Long conversationId,
                                                       Long previousSessionId,
                                                       String userChoice,
                                                       boolean userUnderstood,
                                                       String text,
                                                       List<String> objectIds,
                                                       String outputLanguage) {
        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);
        if (outputLanguage != null && !outputLanguage.isBlank()) {
            conversationService.setOutputLanguage(conv, outputLanguage);
        }
        VerlaSession previous = previousSessionId == null ? null : sessionRepository.findById(previousSessionId);
        VerlaTurn baseTurn = previous == null
                ? turnRepository.findRecentByConversation(conversationId, 1).stream().findFirst().orElse(null)
                : turnRepository.findById(previous.getTurnId());
        if (baseTurn == null || !conversationId.equals(baseTurn.getConversationId())) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND);
        }

        VerlaTurn turn = turnRepository.findByIdForUpdate(baseTurn.getId());
        String normalizedChoice = normalizeClarifyChoice(userChoice);
        String messageText = buildContinueClarifyUserMessageText(normalizedChoice, text);
        VerlaMessage userMessage = VerlaMessage.builder()
                .conversationId(conversationId)
                .turnId(turn.getId())
                .role("user")
                .textContent(messageText)
                .attachmentsJson(objectIds == null || objectIds.isEmpty()
                        ? null : serializeJson(objectIds.stream()
                        .map(objectId -> Map.<String, Object>of("objectId", objectId))
                        .toList()))
                .blocksJson(serializeJson(Map.of(
                        "phase", "assignment_clarify",
                        "userChoice", normalizedChoice == null ? "" : normalizedChoice,
                        "userUnderstood", userUnderstood)))
                .createdAt(LocalDateTime.now())
                .build();
        messageRepository.save(userMessage);

        String resolvedIntent = isAssignmentIntent(turn.getResolvedIntent())
                ? turn.getResolvedIntent() : "ASSIGNMENT";
        Map<String, Object> resolvedSlots = parseSlotsJson(turn.getResolvedSlotsJson());

        // Both choices route to Phase 2 (deep_understanding), differing only by userUnderstood.
        refreshConversationVersion(conv,
                conversationRepository.incrementVersionAndGet(conversationId));
        VerlaSession nextSession = spawnAssignmentDeepUnderstandingSession(
                conv, turn, resolvedIntent, resolvedSlots, userUnderstood);

        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(userMessage.getId())
                .planSessionId(turn.getPlanSessionId())
                .agentSessionId(nextSession.getId())
                .build();
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult finalizeAssignmentClarify(String userId, Long conversationId,
                                                       Long previousSessionId,
                                                       String formId,
                                                       String title,
                                                       Map<String, Object> reservedFields,
                                                       List<Map<String, Object>> appendAskAnswers,
                                                       Map<String, Object> requirementForm,
                                                       List<String> objectIds,
                                                       String outputLanguage) {
        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);
        if (outputLanguage != null && !outputLanguage.isBlank()) {
            conversationService.setOutputLanguage(conv, outputLanguage);
        }
        VerlaSession previous = previousSessionId == null ? null : sessionRepository.findById(previousSessionId);
        VerlaTurn baseTurn = previous == null
                ? turnRepository.findRecentByConversation(conversationId, 1).stream().findFirst().orElse(null)
                : turnRepository.findById(previous.getTurnId());
        if (baseTurn == null || !conversationId.equals(baseTurn.getConversationId())) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND);
        }

        List<Map<String, Object>> normalizedAnswers = normalizeAppendAskAnswers(appendAskAnswers);
        VerlaTurn turn = turnRepository.findByIdForUpdate(baseTurn.getId());

        // 同一 turn 已提交过 → 幂等返回第一次结果，避免重复建消息/session 与双跑。
        // 先按 formId 精确匹配；formId 在前端不同加载路径下可能不一致，再按 turn 兜底。
        VerlaMessage existing = null;
        if (formId != null && !formId.isBlank()) {
            existing = messageRepository.findUserClarifyByTurnAndFormIdForUpdate(turn.getId(), formId);
        }
        if (existing == null) {
            existing = messageRepository.findUserFinalizeByTurnForUpdate(turn.getId());
        }
        if (existing != null) {
            log.info("[Verla] finalize duplicate ignored cid={} turnId={} formId={} messageId={}",
                    conversationId, turn.getId(), formId, existing.getId());
            return SendMessageResult.builder()
                    .turnId(turn.getId())
                    .userMessageId(existing.getId())
                    .planSessionId(turn.getPlanSessionId())
                    .agentSessionId(turn.getAgentSessionId())
                    .build();
        }

        // finalize 请求只带表单可编辑字段；交付物计数来自上一步识别结果，必须合并后再做商业化校验。
        Map<String, Object> effectiveRequirementForm =
                mergeRequirementFormWithInferred(turn, requirementForm, reservedFields);
        assertAssignmentFinalizeEntitlements(userId, conversationId, turn.getId(),
                normalizeAssignmentRequirementForm(effectiveRequirementForm, reservedFields, normalizedAnswers, null));

        String messageText = buildClarifyUserMessageText(
                "generation", "", reservedFields, normalizedAnswers, requirementForm);
        Map<String, Object> blocks = new LinkedHashMap<>();
        blocks.put("phase", "assignment_clarify");
        blocks.put("userChoice", "generation");
        if (formId != null && !formId.isBlank()) {
            blocks.put("formId", formId);
        }
        if (title != null && !title.isBlank()) {
            blocks.put("title", title);
        }
        blocks.put("reservedFields", reservedFields == null ? Map.of() : reservedFields);
        blocks.put("appendAskAnswers", normalizedAnswers);
        blocks.put("requirementForm", requirementForm == null ? Map.of() : requirementForm);
        VerlaMessage userMessage = VerlaMessage.builder()
                .conversationId(conversationId)
                .turnId(turn.getId())
                .role("user")
                .textContent(messageText)
                .attachmentsJson(objectIds == null || objectIds.isEmpty()
                        ? null : serializeJson(objectIds.stream()
                        .map(objectId -> Map.<String, Object>of("objectId", objectId))
                        .toList()))
                .blocksJson(serializeJson(blocks))
                .createdAt(LocalDateTime.now())
                .build();
        messageRepository.save(userMessage);

        String resolvedIntent = isAssignmentIntent(turn.getResolvedIntent())
                ? turn.getResolvedIntent() : "ASSIGNMENT";
        Map<String, Object> resolvedSlots = parseSlotsJson(turn.getResolvedSlotsJson());

        refreshConversationVersion(conv,
                conversationRepository.incrementVersionAndGet(conversationId));
        VerlaSession nextSession = spawnAssignmentClarifySession(
                conv, turn, resolvedIntent, resolvedSlots,
                "", objectIds, reservedFields, normalizedAnswers, requirementForm);

        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(userMessage.getId())
                .planSessionId(turn.getPlanSessionId())
                .agentSessionId(nextSession.getId())
                .build();
    }

    /**
     * 商业化拦截统一在 finalize（confirm/skip）判定，按 额度 &gt; 输出类型 &gt; 文件数 短路，
     * 保证一次只抛一个可购买错误。签名期不再做套餐判定，否则弹窗会早于追问表单出现。
     */
    private void assertAssignmentFinalizeEntitlements(String userId, Long conversationId, Long turnId,
                                                      Map<String, Object> normalizedRequirementForm) {
        verlaQuotaService.assertSufficientForAssignmentRun(userId, turnId);
        EffectiveEntitlements entitlements = entitlementService.getEffectiveEntitlements(userId);
        entitlementService.assertAssignmentOutputAllowed(entitlements, normalizedRequirementForm);
        entitlementService.assertAssignmentFileLimit(entitlements, conversationId);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public SendMessageResult startAssignmentRunFromFinalClarify(String userId, Long conversationId) {
        VerlaConversation conv = conversationService.loadWritable(userId, conversationId);
        VerlaTurn latest = turnRepository.findRecentByConversation(conversationId, 1)
                .stream().findFirst().orElse(null);
        if (latest == null) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND);
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(latest.getId());
        Map<String, Object> finalClarifyResult = findLatestFinalClarifyResult(turn);
        if (finalClarifyResult.isEmpty()) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE,
                    "assignment clarify is not finalized");
        }
        // 交付语言锁定值优先：用户 finalize 提交的值覆盖 DU/clarify 预测值，再随运行命令下发。
        finalClarifyResult = applyLockedDeliverableLanguage(turn, finalClarifyResult);

        analyticsService.capture(userId, AnalyticsEvents.ASSIGNMENT_GENERATION_STARTED, Map.of(
                "conversation_id", conversationId,
                "task_type", "assignment"));

        VerlaSession runSession = spawnAssignmentRunSession(
                conv,
                turn,
                isAssignmentIntent(turn.getResolvedIntent()) ? turn.getResolvedIntent() : "ASSIGNMENT",
                finalClarifyResult);
        return SendMessageResult.builder()
                .turnId(turn.getId())
                .userMessageId(turn.getUserMessageId())
                .planSessionId(turn.getPlanSessionId())
                .agentSessionId(runSession.getId())
                .build();
    }

    /**
     * PLAN_NEEDS_CLARIFY：turn 进入 AWAITING_CLARIFY，等用户再次提交。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void onPlanNeedsClarify(Long planSessionId, Map<String, Object> clarifyBlock) {
        VerlaSession planSession = sessionRepository.findByIdForUpdate(planSessionId);
        if (planSession == null) {
            log.warn("[Verla] onPlanNeedsClarify: plan session missing id={}", planSessionId);
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(planSession.getTurnId());

        // plan session 终态 SUCCEEDED（追问也算 plan 完成它的活）
        SessionStatus curSess = SessionStatus.valueOf(planSession.getStatus());
        if (!curSess.isTerminal()) {
            SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_COMPLETED);
            planSession.setStatus(nextSess.name());
            planSession.setEndedAt(LocalDateTime.now());
            planSession.setUpdatedAt(LocalDateTime.now());
            planSession.setResultJson(serializeJson(Map.of("clarify", clarifyBlock)));
            sessionRepository.save(planSession);
        }

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        if (curTurn == TurnStatus.PLANNING) {
            TurnStatus nextTurn = turnStateMachine.next(curTurn, TurnEvent.PLAN_CLARIFY);
            turn.setStatus(nextTurn.name());
            turn.setUpdatedAt(LocalDateTime.now());
            turn.setLastProgressAt(LocalDateTime.now());
            turnRepository.save(turn);
        }

        // 写一条 assistant clarify 消息
        VerlaMessage assistant = VerlaMessage.builder()
                .conversationId(turn.getConversationId())
                .turnId(turn.getId())
                .role("assistant")
                .textContent(extractClarifyText(clarifyBlock))
                .blocksJson(serializeJson(clarifyBlock))
                .createdAt(LocalDateTime.now())
                .build();
        messageRepository.save(assistant);
    }

    // ==========================================================
    // 3) Agent 阶段事件回调（PR-14 起会更细，这里先打底）
    // ==========================================================

    /**
     * AGENT_STARTED：agent session DISPATCHING → RUNNING。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void onAgentStarted(Long agentSessionId) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        SessionStatus cur = SessionStatus.valueOf(s.getStatus());
        if (cur == SessionStatus.DISPATCHING) {
            SessionStatus next = sessionStateMachine.next(cur, SessionEvent.AGENT_STARTED);
            s.setStatus(next.name());
            s.setStartedAt(s.getStartedAt() == null ? LocalDateTime.now() : s.getStartedAt());
            s.setLastProgressAt(LocalDateTime.now());
            s.setUpdatedAt(LocalDateTime.now());
            sessionRepository.save(s);
        }
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onFileChatStarted(Long agentSessionId) {
        onAgentStarted(agentSessionId);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onAssignmentChatStarted(Long agentSessionId) {
        onAgentStarted(agentSessionId);
    }

    /**
     * AGENT_COMPLETED：agent session SUCCEEDED + turn COMPLETED。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public boolean onAgentCompleted(Long agentSessionId, Map<String, Object> result) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return false;
        }
        SessionStatus curSess = SessionStatus.valueOf(s.getStatus());
        if (curSess.isTerminal()) return false;
        if (curSess == SessionStatus.CANCELLING) {
            onAgentCancelled(agentSessionId);
            return false;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());
        SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_COMPLETED);
        s.setStatus(nextSess.name());
        s.setEndedAt(LocalDateTime.now());
        s.setUpdatedAt(LocalDateTime.now());
        s.setResultJson(serializeJson(result));
        sessionRepository.save(s);

        if (VerlaSessionKind.SIMULATION.name().equals(s.getKind())
                && s.getQuotaLedgerId() == null) {
            VerlaConversation simulationConversation =
                    conversationRepository.findById(s.getConversationId());
            if (simulationConversation != null) {
                Long simulationLedgerId = verlaQuotaService.recordSimulationUsage(
                        simulationConversation.getUserId(),
                        s.getId(),
                        simulationConversation.getTitle());
                if (simulationLedgerId != null) {
                    s.setQuotaLedgerId(simulationLedgerId);
                    s.setQuotaAmount(1L);
                    s.setUpdatedAt(LocalDateTime.now());
                    sessionRepository.save(s);
                }
            }
        }

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        boolean agentTurnJustFinished = (curTurn == TurnStatus.RUNNING_AGENT);
        if (curTurn == TurnStatus.RUNNING_AGENT) {
            TurnStatus nextTurn = turnStateMachine.next(curTurn, TurnEvent.AGENT_OK);
            turn.setStatus(nextTurn.name());
            turn.setEndedAt(LocalDateTime.now());
            turn.setUpdatedAt(LocalDateTime.now());
            turn.setLastProgressAt(LocalDateTime.now());
            turnRepository.save(turn);
        }

        if (agentTurnJustFinished) {
            // Workforce status is a phase marker; keep it before any final assistant
            // reply so history restores the completed stage before its output.
            persistAgentWorkforceCompletionMessage(turn, agentSessionId);
            String reply = extractAssistantReply(result);
            if (reply != null && !reply.isBlank()) {
                VerlaMessage assistant = VerlaMessage.builder()
                        .conversationId(turn.getConversationId())
                        .turnId(turn.getId())
                        .role(resolveMessageRole(result))
                        .sourceSessionId(agentSessionId)
                        .textContent(reply)
                        .blocksJson(serializeJson(sanitizeAssistantBlocks(result)))
                        .createdAt(LocalDateTime.now())
                        .build();
                messageRepository.save(assistant);
            }
        }

        if (turn != null) {
            conversationRepository.incrementVersion(turn.getConversationId());
        }

        publishAssignmentRunSlotReleased(agentSessionId);
        return agentTurnJustFinished;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onFileChatCompleted(Long agentSessionId, Map<String, Object> result) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());
        Map<String, Object> safeResult = result == null ? Map.of() : result;
        String objectId = resolveFileChatObjectId(turn, safeResult);

        SessionStatus curSess = SessionStatus.valueOf(s.getStatus());
        if (!curSess.isTerminal()) {
            SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_COMPLETED);
            s.setStatus(nextSess.name());
            s.setEndedAt(LocalDateTime.now());
            s.setUpdatedAt(LocalDateTime.now());
            s.setResultJson(serializeJson(safeResult));
            sessionRepository.save(s);
        }

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        boolean justCompleted = (curTurn == TurnStatus.RUNNING_AGENT);
        if (curTurn == TurnStatus.RUNNING_AGENT) {
            TurnStatus nextTurn = turnStateMachine.next(curTurn, TurnEvent.AGENT_OK);
            turn.setStatus(nextTurn.name());
            turn.setEndedAt(LocalDateTime.now());
            turn.setUpdatedAt(LocalDateTime.now());
            turn.setLastProgressAt(LocalDateTime.now());
            turnRepository.save(turn);
        }

        if (justCompleted) {
            String reply = extractFileChatAssistantReply(safeResult);
            if (reply != null && !reply.isBlank()) {
                VerlaMessage assistant = VerlaMessage.builder()
                        .conversationId(turn.getConversationId())
                        .turnId(turn.getId())
                        .role("assistant")
                        .sourceSessionId(agentSessionId)
                        .textContent(reply)
                        .blocksJson(serializeJson(withEventTypeWithoutStageForFrontend(
                                safeResult, "FILE_CHAT_COMPLETED")))
                        .scene(FileChatMessageMeta.SCENE_FILE_CHAT)
                        .metaJson(VerlaFileChatMetadataHelper.writeMessageMeta(
                                FileChatMessageMeta.builder()
                                        .scene(FileChatMessageMeta.SCENE_FILE_CHAT)
                                        .objectId(objectId)
                                        .build()))
                        .createdAt(LocalDateTime.now())
                        .build();
                messageRepository.save(assistant);
            }
        }

        conversationRepository.incrementVersion(turn.getConversationId());
    }

    /**
     * ASSIGNMENT_CHAT_COMPLETED：turn AGENT_OK + 写 assistant 消息（隔离历史 scene=ASSIGNMENT_CHAT）。
     * 仿 {@link #onFileChatCompleted}：read 写 finalText；write（READY 后）收尾文案 + perFile 进 blocksJson。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void onAssignmentChatCompleted(Long agentSessionId, Map<String, Object> result) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());
        Map<String, Object> safeResult = result == null ? Map.of() : result;

        SessionStatus curSess = SessionStatus.valueOf(s.getStatus());
        if (!curSess.isTerminal()) {
            SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_COMPLETED);
            s.setStatus(nextSess.name());
            s.setEndedAt(LocalDateTime.now());
            s.setUpdatedAt(LocalDateTime.now());
            s.setResultJson(serializeJson(safeResult));
            sessionRepository.save(s);
        }

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        boolean justCompleted = (curTurn == TurnStatus.RUNNING_AGENT);
        if (curTurn == TurnStatus.RUNNING_AGENT) {
            TurnStatus nextTurn = turnStateMachine.next(curTurn, TurnEvent.AGENT_OK);
            turn.setStatus(nextTurn.name());
            turn.setEndedAt(LocalDateTime.now());
            turn.setUpdatedAt(LocalDateTime.now());
            turn.setLastProgressAt(LocalDateTime.now());
            turnRepository.save(turn);
        }

        entitlementService.markFollowupEditCompleted(agentSessionId);

        if (justCompleted) {
            String reply = extractFileChatAssistantReply(safeResult);
            if (reply != null && !reply.isBlank()
                    && messageRepository.findByTurnRoleScene(
                            turn.getId(), "assistant", FileChatMessageMeta.SCENE_ASSIGNMENT_CHAT) == null) {
                VerlaMessage assistant = VerlaMessage.builder()
                        .conversationId(turn.getConversationId())
                        .turnId(turn.getId())
                        .role("assistant")
                        .sourceSessionId(agentSessionId)
                        .textContent(reply)
                        .blocksJson(serializeAssignmentChatBlocks(
                                buildAssignmentChatAssistantBlocks(safeResult, turn.getId())))
                        .scene(FileChatMessageMeta.SCENE_ASSIGNMENT_CHAT)
                        .metaJson(VerlaFileChatMetadataHelper.writeMessageMeta(
                                FileChatMessageMeta.builder()
                                        .scene(FileChatMessageMeta.SCENE_ASSIGNMENT_CHAT)
                                        .build()))
                        .createdAt(LocalDateTime.now())
                        .build();
                messageRepository.save(assistant);
            }
        }

        conversationRepository.incrementVersion(turn.getConversationId());
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onAssignmentDeepUnderstandingCompleted(Long agentSessionId, Map<String, Object> result) {
        Map<String, Object> normalizedResult = normalizeDeepUnderstandingResult(result);
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());

        SessionStatus curSess = SessionStatus.valueOf(s.getStatus());
        if (!curSess.isTerminal()) {
            SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_COMPLETED);
            s.setStatus(nextSess.name());
            s.setEndedAt(LocalDateTime.now());
            s.setUpdatedAt(LocalDateTime.now());
            s.setResultJson(serializeJson(normalizedResult));
            sessionRepository.save(s);
        }

        String reply = extractAssistantReply(normalizedResult);
        if (reply != null && !reply.isBlank()) {
            VerlaMessage assistant = VerlaMessage.builder()
                    .conversationId(turn.getConversationId())
                    .turnId(turn.getId())
                    .role("assistant")
                    .sourceSessionId(agentSessionId)
                    .textContent(reply)
                    .blocksJson(serializeJson(withEventTypeWithoutStageForFrontend(
                            normalizedResult, "ASSIGNMENT_DEEP_UNDERSTANDING_COMPLETED")))
                    .createdAt(LocalDateTime.now())
                    .build();
            messageRepository.save(assistant);
        }

        conversationRepository.incrementVersion(turn.getConversationId());
    }

    /**
     * Persists the dedicated clarify-form-ready checkpoint.
     *
     * This event is intentionally separate from deep-understanding completion:
     * deep understanding may keep the user in chat, while this checkpoint is the
     * first moment the frontend should hydrate and render the follow-up form.
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void onAssignmentClarifyFormReady(Long agentSessionId, Map<String, Object> result) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());

        // FORM_READY 下发稳定 formId，避免前端在 SSE / 历史恢复两条路径上各自回退出不同 id。
        Map<String, Object> formPayload = withStableClarifyFormId(result, agentSessionId);

        SessionStatus curSess = SessionStatus.valueOf(s.getStatus());
        if (!curSess.isTerminal()) {
            SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_COMPLETED);
            s.setStatus(nextSess.name());
            s.setEndedAt(LocalDateTime.now());
            s.setUpdatedAt(LocalDateTime.now());
            s.setResultJson(serializeJson(formPayload));
            sessionRepository.save(s);
        }

        String reply = extractAssistantReply(formPayload);
        VerlaMessage assistant = VerlaMessage.builder()
                .conversationId(turn.getConversationId())
                .turnId(turn.getId())
                .role("assistant")
                .sourceSessionId(agentSessionId)
                .textContent(reply == null ? "" : reply)
                .blocksJson(serializeJson(withEventTypeWithoutStageForFrontend(
                        formPayload, "ASSIGNMENT_CLARIFY_FORM_READY")))
                .createdAt(LocalDateTime.now())
                .build();
        messageRepository.save(assistant);

        conversationRepository.incrementVersion(turn.getConversationId());
    }

    /** FORM_READY 下发稳定 formId（按发起表单的 session），供前端实时/历史两条路径共用。 */
    private Map<String, Object> withStableClarifyFormId(Map<String, Object> payload, Long sessionId) {
        Map<String, Object> enriched = new LinkedHashMap<>(payload);
        enriched.putIfAbsent("formId", "form-" + sessionId);
        return enriched;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onAssignmentClarifyCompleted(Long agentSessionId, Map<String, Object> result) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());

        SessionStatus curSess = SessionStatus.valueOf(s.getStatus());
        boolean justCompleted = !curSess.isTerminal();
        if (justCompleted) {
            SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_COMPLETED);
            s.setStatus(nextSess.name());
            s.setEndedAt(LocalDateTime.now());
            s.setUpdatedAt(LocalDateTime.now());
            s.setResultJson(serializeJson(result));
            sessionRepository.save(s);
        }

        String reply = extractAssistantReply(result);
        if (reply != null && !reply.isBlank()) {
            VerlaMessage assistant = VerlaMessage.builder()
                    .conversationId(turn.getConversationId())
                    .turnId(turn.getId())
                    .role("assistant")
                    .sourceSessionId(agentSessionId)
                    .textContent(reply)
                    .blocksJson(serializeJson(withEventTypeWithoutStage(
                            result, "ASSIGNMENT_CLARIFY_COMPLETED")))
                    .createdAt(LocalDateTime.now())
                    .build();
            messageRepository.save(assistant);
        }

        conversationRepository.incrementVersion(turn.getConversationId());

        // Auto-run: clarify signals ready → immediately spawn CMD_ASSIGNMENT_RUN in the same transaction.
        // justCompleted guard prevents duplicate spawning on event replay.
        if (justCompleted && Boolean.TRUE.equals(result.get("isReadyForGeneration"))) {
            VerlaConversation conv = conversationRepository.findById(turn.getConversationId());
            String intent = isAssignmentIntent(turn.getResolvedIntent())
                    ? turn.getResolvedIntent() : "ASSIGNMENT";
            log.info("[Verla] clarify isReadyForGeneration=true, auto-spawn run session turnId={} intent={}",
                    turn.getId(), intent);
            analyticsService.capture(conv.getUserId(), AnalyticsEvents.ASSIGNMENT_GENERATION_STARTED, Map.of(
                    "conversation_id", turn.getConversationId(),
                    "task_type", "assignment"));
            try {
                // 自动开跑与手动开跑同一口径：交付语言锁定值覆盖 clarify 结果里的预测值。
                spawnAssignmentRunSession(conv, turn, intent, applyLockedDeliverableLanguage(turn, result));
            } catch (RuntimeException ex) {
                handleAssignmentAutoRunSetupFailure(conv, turn, result, ex);
            }
        }
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onAssignmentInitCompleted(Long agentSessionId, Map<String, Object> result) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());

        SessionStatus curSess = SessionStatus.valueOf(s.getStatus());
        boolean justCompleted = !curSess.isTerminal();
        if (justCompleted) {
            SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_COMPLETED);
            s.setStatus(nextSess.name());
            s.setEndedAt(LocalDateTime.now());
            s.setUpdatedAt(LocalDateTime.now());
            s.setResultJson(serializeJson(result));
            sessionRepository.save(s);
        }

        String reply = extractAssistantReply(result);
        if (reply != null && !reply.isBlank()) {
            String thinking = result.get("thinking") instanceof String t && !t.isBlank() ? t : null;
            VerlaMessage assistant = VerlaMessage.builder()
                    .conversationId(turn.getConversationId())
                    .turnId(turn.getId())
                    .role("assistant")
                    .sourceSessionId(agentSessionId)
                    .textContent(reply)
                    .blocksJson(serializeJson(withEventTypeWithoutStage(
                            result, "ASSIGNMENT_INIT_COMPLETED")))
                    .metaJson(thinking != null ? serializeJson(Map.of("thinking", thinking)) : null)
                    .createdAt(LocalDateTime.now())
                    .build();
            messageRepository.save(assistant);
        }

        persistAssignmentPredictedOutputLanguage(turn, result);
        conversationRepository.incrementVersion(turn.getConversationId());

    }

    private void persistAssignmentPredictedOutputLanguage(VerlaTurn turn, Map<String, Object> result) {
        if (turn == null || turn.getConversationId() == null || result == null || result.isEmpty()) {
            return;
        }
        String raw = null;
        Object camel = result.get("outputLanguage");
        if (camel instanceof String s && !s.isBlank()) {
            raw = s;
        } else {
            Object snake = result.get("output_language");
            if (snake instanceof String s && !s.isBlank()) {
                raw = s;
            }
        }
        if (raw == null) {
            // init 缺 <output_language> 时 Python 已回退 english；这里同样落库 english，
            // 后续 clarify/run 一律以 init 的输出为准，绝不回退 Dashboard/会话语言。
            raw = "english";
        }
        VerlaConversation conv = conversationRepository.findById(turn.getConversationId());
        if (conv == null) {
            return;
        }
        log.info("[Verla] assignment init predicted output_language={} conversationId={}",
                raw, turn.getConversationId());
        conversationService.setAssignmentPredictedOutputLanguage(conv, raw);
    }

    // req:MIG-001 本方法与 main 的调用点一并缺席 —— release 在 continueAssignmentClarify 里用它做
    // 「同一 turn 只允许一条在途 deep_understanding」的单飞保护，main 的 continueAssignmentClarify 没有该调用。
    // 并行派发后 auto-advance hand-off 被删除，此处暂时没有调用者，先注释保留，等单飞保护那次提交一起恢复。
    // 恢复时取消注释即可（实现与 release/2.1.0 逐字一致）。
    //   /**
    //    * 同一 turn 是否已有「在途」的 deep_understanding session。
    //    * <p>
    //    * 用于理解阶段的单飞保护：等待表单期间用户重复发消息时，不能再为同一 turn spawn 第二条
    //    * deep_understanding（否则多条 deep 并发、抢网关、拖慢表单返回）。判定方式：该 turn 下存在
    //    * 非终态 session，且该 session 的派发命令是 {@code cmd.assignment.deep_understanding}
    //    * （session 的 kind/featureCode 无法区分 init/deep，派发命令动作才是唯一判据）。
    //    * <p>
    //    * 只挡「deep 在途」而非「任何 session 在途」：这样首个携带作业要求的 deepen 在 INIT 期间
    //    * 仍可正常派发（避免丢掉用户输入），而重复的 deepen 会被拦下。合法的“填表后补充材料”
    //    * 不受影响——此时上一轮 session 已终态（SUCCEEDED）。
    //    */
    //   private boolean hasInFlightDeepUnderstandingSession(Long turnId) {
    //       String deepAction = VerlaCommandAction.CMD_ASSIGNMENT_DEEP_UNDERSTANDING.getCode();
    //       return sessionRepository.findByTurn(turnId).stream()
    //               .filter(s -> s.getStatus() != null && !SessionStatus.valueOf(s.getStatus()).isTerminal())
    //               .anyMatch(s -> mqOutboxService.findLatestStatusBySessionIdAndActions(
    //                       s.getId(), List.of(deepAction)) != null);
    //   }

    /**
     * 已确定没有投递的命令在本地结束，沿用原终态和退款路径。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void onUndeliveredCommand(MqOutbox command) {
        Long id = command.getSessionId();
        VerlaSession session = sessionRepository.findByIdForUpdate(id);
        if (session == null) return;
        SessionStatus status = SessionStatus.valueOf(session.getStatus());
        if (status != SessionStatus.DISPATCHING && status != SessionStatus.CANCELLING) return;
        boolean cancelled = status == SessionStatus.CANCELLING;
        if ("cmd.note.generate".equals(command.getAction())) {
            try {
                var payload = objectMapper.readTree(command.getPayload()).path("payload");
                eventPublisher.publishEvent(new UndeliveredNote(session.getConversationId(),
                        payload.path("mode").asText(null), payload.path("attemptId").asText(null), cancelled));
            } catch (java.io.IOException ex) {
                throw new IllegalStateException("Cannot identify undelivered note", ex);
            }
        }
        if (cancelled) {
            onAgentCancelled(id);
        } else {
            onAgentFailed(id, Map.of("code", "MQ_UNDELIVERED", "message", "Command was not routed"));
        }
    }

    public record UndeliveredNote(Long conversationId, String mode, String attemptId, boolean cancelled) {}

    @Transactional(propagation = Propagation.REQUIRED)
    public void onAgentFailed(Long agentSessionId, Map<String, Object> errorBlock) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        SessionStatus curSess = SessionStatus.valueOf(s.getStatus());
        if (curSess.isTerminal()) return;
        if (curSess == SessionStatus.CANCELLING) {
            onAgentCancelled(agentSessionId);
            return;
        }
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());
        SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_FAILED);
        s.setStatus(nextSess.name());
        s.setEndedAt(LocalDateTime.now());
        s.setUpdatedAt(LocalDateTime.now());
        s.setErrorJson(serializeJson(errorBlock));
        sessionRepository.save(s);

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        if (curTurn == TurnStatus.CREATED) {
            curTurn = turnStateMachine.next(curTurn, TurnEvent.SKIP_PLAN);
        }
        boolean agentTurnJustFailed = !curTurn.isTerminal();
        if (!curTurn.isTerminal()) {
            TurnStatus nextTurn = turnStateMachine.next(curTurn, TurnEvent.AGENT_FAIL);
            turn.setStatus(nextTurn.name());
            turn.setEndedAt(LocalDateTime.now());
            turn.setUpdatedAt(LocalDateTime.now());
            turn.setErrorJson(serializeJson(errorBlock));
            turnRepository.save(turn);
        }

        if (agentTurnJustFailed) {
            String reply = extractFailureReply(errorBlock);
            if (reply != null && !reply.isBlank()) {
                VerlaMessage message = VerlaMessage.builder()
                        .conversationId(turn.getConversationId())
                        .turnId(turn.getId())
                        .role(resolveMessageRole(errorBlock))
                        .sourceSessionId(agentSessionId)
                        .textContent(reply)
                        .blocksJson(serializeJson(withoutTopLevelStage(errorBlock)))
                        .createdAt(LocalDateTime.now())
                        .build();
                messageRepository.save(message);
            }
        }

        // ✦ 商业化退款：Agent 失败 → 按 sessionId 反查 quota_ledger_id 全额退款；幂等。
        verlaQuotaService.refundBySessionId(agentSessionId, "agent_failed");

        publishAssignmentRunSlotReleased(agentSessionId);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onAssignmentCompleted(Long agentSessionId, Map<String, Object> result) {
        boolean justCompleted = onAgentCompleted(agentSessionId, result);
        VerlaSession s = sessionRepository.findById(agentSessionId);
        if (s != null) {
            VerlaTurn turn = turnRepository.findById(s.getTurnId());
            if (turn != null) {
                VerlaConversation conversation = conversationRepository.findById(turn.getConversationId());
                if (conversation != null && conversation.getUserId() != null) {
                    analyticsService.capture(conversation.getUserId(), AnalyticsEvents.ASSIGNMENT_GENERATION_SUCCEEDED, Map.of(
                            "conversation_id", turn.getConversationId(),
                            "task_type", "assignment"));
                    if (justCompleted) {
                        eventPublisher.publishEvent(new AssignmentCompletionNotificationEvent(
                                conversation.getId(),
                                turn.getId(),
                                agentSessionId,
                                conversation.getUserId(),
                                conversation.getTitle()));
                    }
                }
            }
        }
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onAssignmentFailed(Long agentSessionId, Map<String, Object> errorBlock) {
        onAgentFailed(agentSessionId, errorBlock);
        VerlaSession s = sessionRepository.findById(agentSessionId);
        if (s != null) {
            VerlaTurn turn = turnRepository.findById(s.getTurnId());
            if (turn != null) {
                Map<String, Object> props = new HashMap<>();
                props.put("conversation_id", turn.getConversationId());
                props.put("task_type", "assignment");
                Object code = errorBlock.get("code");
                if (code != null) {
                    props.put("error_code", String.valueOf(code));
                }
                VerlaConversation conversation = conversationRepository.findById(turn.getConversationId());
                if (conversation != null && conversation.getUserId() != null) {
                    analyticsService.capture(conversation.getUserId(), AnalyticsEvents.ASSIGNMENT_GENERATION_FAILED, props);
                }
            }
        }
    }

    private void handleAssignmentAutoRunSetupFailure(VerlaConversation conv,
                                                     VerlaTurn turn,
                                                     Map<String, Object> finalClarifyResult,
                                                     RuntimeException ex) {
        Long runSessionId = turn.getAgentSessionId();
        VerlaSession runSession = runSessionId == null ? null : sessionRepository.findByIdForUpdate(runSessionId);
        Map<String, Object> normalizedFinalClarifyResult = safeNormalizeAssignmentFinalClarifyResult(finalClarifyResult);
        EffectiveEntitlements entitlements = conv == null
                ? null
                : entitlementService.getEffectiveEntitlements(conv.getUserId());
        Map<String, Object> diagnostics = buildAssignmentAutoRunDiagnostics(
                finalClarifyResult,
                normalizedFinalClarifyResult,
                entitlements == null ? Set.of() : entitlements.allowedOutputTypes());
        Map<String, Object> errorBlock = buildAssignmentAutoRunFailureBlock(ex, diagnostics);
        log.warn("[Verla] assignment auto-run setup failed conversationId={} turnId={} sessionId={} diagnostics={}",
                turn.getConversationId(), turn.getId(), runSessionId, diagnostics, ex);

        if (runSession != null) {
            SessionStatus curSess = SessionStatus.valueOf(runSession.getStatus());
            if (!curSess.isTerminal()) {
                SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_FAILED);
                runSession.setStatus(nextSess.name());
                runSession.setEndedAt(LocalDateTime.now());
                runSession.setUpdatedAt(LocalDateTime.now());
                runSession.setErrorJson(serializeJson(errorBlock));
                sessionRepository.save(runSession);
            }
        }

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        if (!curTurn.isTerminal()) {
            TurnStatus nextTurn = turnStateMachine.next(curTurn, TurnEvent.AGENT_FAIL);
            turn.setStatus(nextTurn.name());
            turn.setEndedAt(LocalDateTime.now());
            turn.setUpdatedAt(LocalDateTime.now());
            turn.setErrorJson(serializeJson(errorBlock));
            turnRepository.save(turn);
        }

        String reply = extractFailureReply(errorBlock);
        if (reply != null && !reply.isBlank()) {
            VerlaMessage message = VerlaMessage.builder()
                    .conversationId(turn.getConversationId())
                    .turnId(turn.getId())
                    .role("assistant")
                    .sourceSessionId(runSessionId)
                    .textContent(reply)
                    .blocksJson(serializeJson(withEventTypeWithoutStageForFrontend(
                            errorBlock, "ASSIGNMENT_FAILED")))
                    .createdAt(LocalDateTime.now())
                    .build();
            messageRepository.save(message);
        }

        conversationRepository.incrementVersion(turn.getConversationId());

        if (runSessionId != null) {
            verlaQuotaService.refundBySessionId(runSessionId, "assignment_auto_run_setup_failed");
            publishAssignmentRunSlotReleased(runSessionId);
        }

        if (conv != null && conv.getUserId() != null) {
            Map<String, Object> props = new HashMap<>();
            props.put("conversation_id", turn.getConversationId());
            props.put("task_type", "assignment");
            props.put("failure_stage", "assignment_auto_run_setup");
            props.put("error_message", ex.getMessage());
            if (errorBlock.get("code") != null) {
                props.put("error_code", String.valueOf(errorBlock.get("code")));
            }
            analyticsService.capture(conv.getUserId(), AnalyticsEvents.ASSIGNMENT_GENERATION_FAILED, props);
        }
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onFileChatFailed(Long agentSessionId, Map<String, Object> errorBlock) {
        onAgentFailed(agentSessionId, errorBlock);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onAssignmentChatFailed(Long agentSessionId, Map<String, Object> errorBlock) {
        entitlementService.releaseFollowupEdit(agentSessionId, "assignment_chat_failed");
        onAgentFailed(agentSessionId, errorBlock);
    }

    /**
     * AGENT_CANCELLED：agent session CANCELLED + turn CANCELLED。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public void onAgentCancelled(Long agentSessionId) {
        VerlaSession s = sessionRepository.findByIdForUpdate(agentSessionId);
        if (s == null) {
            return;
        }
        SessionStatus curSess = SessionStatus.valueOf(s.getStatus());
        if (curSess.isTerminal()) return;
        VerlaTurn turn = turnRepository.findByIdForUpdate(s.getTurnId());
        SessionStatus nextSess = sessionStateMachine.next(curSess, SessionEvent.AGENT_CANCELLED);
        s.setStatus(nextSess.name());
        s.setEndedAt(LocalDateTime.now());
        s.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(s);

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        // Python can report cancellation before Java has received a cancel request.
        boolean writing = "AI_DETECTION".equals(s.getFeatureCode()) || "AI_HUMANIZER".equals(s.getFeatureCode());
        boolean ownsTurn = !writing || agentSessionId.equals(turn.getActiveSessionId());
        if (ownsTurn && (curTurn == TurnStatus.CANCELLING || (writing && curTurn == TurnStatus.RUNNING_AGENT))) {
            if (curTurn == TurnStatus.RUNNING_AGENT) {
                curTurn = turnStateMachine.next(curTurn, TurnEvent.USER_CANCEL);
            }
            TurnStatus nextTurn = turnStateMachine.next(curTurn, TurnEvent.CANCEL_CONFIRMED);
            turn.setStatus(nextTurn.name());
            turn.setEndedAt(LocalDateTime.now());
            turn.setUpdatedAt(LocalDateTime.now());
            turnRepository.save(turn);
        }

        // ✦ 商业化退款：Agent 取消 → 按 sessionId 反查 quota_ledger_id 全额退款；幂等。
        verlaQuotaService.refundBySessionId(agentSessionId, "agent_cancelled");

        publishAssignmentRunSlotReleased(agentSessionId);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onFileChatCancelled(Long agentSessionId) {
        onAgentCancelled(agentSessionId);
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public void onAssignmentChatCancelled(Long agentSessionId) {
        entitlementService.releaseFollowupEdit(agentSessionId, "assignment_chat_cancelled");
        onAgentCancelled(agentSessionId);
    }

    // ==========================================================
    // 4) Session 派发
    // ==========================================================

    /**
     * 创建 plan session 并写 outbox 命令（同事务）
     */
    private VerlaSession spawnPlanSession(
            VerlaConversation conv, VerlaTurn turn, String userText, String attachmentsJson,
            boolean planConfirmRejected) {
        LocalDateTime now = LocalDateTime.now();

        // ── PLAN session：意图识别（主流程）────────────────────────────────────
        VerlaSession s = VerlaSession.builder()
                .conversationId(conv.getId())
                .turnId(turn.getId())
                .kind(VerlaSessionKind.PLAN.name())
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(s);

        s.setCorrelationId(VerlaCorrelationId.of(conv.getId(), turn.getId(), s.getId()));
        SessionStatus afterDispatch = sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH);
        s.setStatus(afterDispatch.name());
        s.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(s);

        VerlaCommandEnvelope intentEnv = buildPlanIntentEnvelope(
                conv, turn, s, userText, planConfirmRejected);
        mqOutboxService.createVerlaCommand(intentEnv, commandExchange,
                VerlaCommandAction.CMD_PLAN_INTENT.getCode());

        // ── TASK_NAME session：仅第一轮对话触发，后续轮次跳过 ──────────────────
        // touchOnNewTurnAndGetVersion 已在 DB 将 turn_count +1，但内存中 conv.turnCount 仍是
        // 旧值（refreshConversationVersion 只刷 version 字段），故第一轮时旧值为 0。
        if (conv.getTurnCount() == null || conv.getTurnCount() == 0) {
            spawnTaskNameSession(conv, turn, userText, attachmentsJson);
        }

        return s;
    }

    /**
     * 为对话标题生成创建独立的轻量 session，并写入 MQ outbox。
     * <p>
     * 该 session 的生命周期与 PLAN session 完全独立：
     * Python 收到 cmd.plan.task_name 后直接调用 ConversationTitleService 并 emit PLAN_TASK_NAME_RESOLVED，
     * Java VerlaConversationTitleEventHandler 接收后更新 verla_conversation.title。
     */
    private void spawnTaskNameSession(VerlaConversation conv, VerlaTurn turn, String userText,
                                      String attachmentsJson) {
        LocalDateTime now = LocalDateTime.now();
        VerlaSession ts = VerlaSession.builder()
                .conversationId(conv.getId())
                .turnId(turn.getId())
                .kind(VerlaSessionKind.TASK_NAME.name())
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(ts);

        ts.setCorrelationId(VerlaCorrelationId.of(conv.getId(), turn.getId(), ts.getId()));
        SessionStatus afterDispatch = sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH);
        ts.setStatus(afterDispatch.name());
        ts.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(ts);

        VerlaCommandEnvelope taskNameEnv = buildPlanTaskNameEnvelope(
                conv, turn, ts, userText, attachmentsJson);
        mqOutboxService.createVerlaCommand(taskNameEnv, commandExchange,
                VerlaCommandAction.CMD_PLAN_TASK_NAME.getCode());
    }

    /**
     * 创建 assignment clarify 首轮 session 并写 outbox 命令（同事务）
     */
    private VerlaSession spawnAssignmentClarifyInitialSession(VerlaConversation conv, VerlaTurn turn,
                                                              String intent,
                                                              Map<String, Object> resolvedSlots) {
        LocalDateTime now = LocalDateTime.now();
        VerlaSession s = VerlaSession.builder()
                .conversationId(conv == null ? turn.getConversationId() : conv.getId())
                .turnId(turn.getId())
                .kind(VerlaSessionKind.ASSIGNMENT.name())
                .featureCode(intent)
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(s);

        s.setCorrelationId(VerlaCorrelationId.of(s.getConversationId(), turn.getId(), s.getId()));
        SessionStatus afterDispatch = sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH);
        s.setStatus(afterDispatch.name());
        s.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(s);

        // turn: DISPATCHING → RUNNING_AGENT（START_AGENT 表示已发出 assignment clarify stage_0）
        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        if (curTurn == TurnStatus.DISPATCHING) {
            TurnStatus next = turnStateMachine.next(curTurn, TurnEvent.START_AGENT);
            turn.setStatus(next.name());
        }
        turn.setActiveSessionId(s.getId());
        turn.setAgentSessionId(s.getId());
        turn.setUpdatedAt(LocalDateTime.now());
        turn.setLastProgressAt(LocalDateTime.now());
        turnRepository.save(turn);

        VerlaCommandEnvelope env = buildAssignmentInitEnvelope(
                conv, turn, s, intent, resolvedSlots);
        mqOutboxService.createVerlaCommand(env, commandExchange,
                VerlaCommandAction.CMD_ASSIGNMENT_INIT.getCode());
        return s;
    }

    /** 派发 assignment init 与 DU；先 init 后 DU，两个 session/correlationId 各自独立。 */
    private VerlaSession spawnAssignmentInitAndDeepUnderstanding(VerlaConversation conv, VerlaTurn turn,
                                                                  String intent,
                                                                  Map<String, Object> resolvedSlots) {
        VerlaSession initSession = spawnAssignmentClarifyInitialSession(conv, turn, intent, resolvedSlots);
        spawnAssignmentDeepUnderstandingSession(conv, turn, intent, resolvedSlots,
                DEFAULT_DU_USER_UNDERSTOOD);
        return initSession;
    }

    private VerlaSession spawnAssignmentDeepUnderstandingSession(VerlaConversation conv, VerlaTurn turn,
                                                                  String intent,
                                                                  Map<String, Object> resolvedSlots,
                                                                  boolean userUnderstood) {
        LocalDateTime now = LocalDateTime.now();
        VerlaSession s = VerlaSession.builder()
                .conversationId(conv == null ? turn.getConversationId() : conv.getId())
                .turnId(turn.getId())
                .kind(VerlaSessionKind.ASSIGNMENT.name())
                .featureCode(intent)
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(s);

        s.setCorrelationId(VerlaCorrelationId.of(s.getConversationId(), turn.getId(), s.getId()));
        s.setStatus(sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH).name());
        s.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(s);

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        if (curTurn == TurnStatus.DISPATCHING) {
            TurnStatus next = turnStateMachine.next(curTurn, TurnEvent.START_AGENT);
            turn.setStatus(next.name());
        }
        VerlaCommandEnvelope env = buildAssignmentDeepUnderstandingEnvelope(
                conv, turn, s, intent, resolvedSlots, userUnderstood);
        mqOutboxService.createVerlaCommand(env, commandExchange,
                VerlaCommandAction.CMD_ASSIGNMENT_DEEP_UNDERSTANDING.getCode());
        return s;
    }

    private VerlaSession spawnAssignmentClarifySession(VerlaConversation conv, VerlaTurn turn,
                                                       String intent, Map<String, Object> resolvedSlots,
                                                       String userText,
                                                       List<String> objectIds,
                                                       Map<String, Object> reservedFields,
                                                       List<Map<String, Object>> appendAskAnswers,
                                                       Map<String, Object> requirementForm) {
        Map<String, Object> normalizedRequirementForm = normalizeAssignmentRequirementForm(
                requirementForm,
                reservedFields,
                appendAskAnswers,
                null);
        LocalDateTime now = LocalDateTime.now();
        VerlaSession s = VerlaSession.builder()
                .conversationId(conv == null ? turn.getConversationId() : conv.getId())
                .turnId(turn.getId())
                .kind(VerlaSessionKind.ASSIGNMENT.name())
                .featureCode(intent)
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(s);

        s.setCorrelationId(VerlaCorrelationId.of(s.getConversationId(), turn.getId(), s.getId()));
        s.setStatus(sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH).name());
        s.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(s);

        turn.setActiveSessionId(s.getId());
        turn.setAgentSessionId(s.getId());
        turn.setUpdatedAt(LocalDateTime.now());
        turn.setLastProgressAt(LocalDateTime.now());
        turnRepository.save(turn);

        EffectiveEntitlements entitlements = entitlementService.getEffectiveEntitlements(
                conv == null ? null : conv.getUserId());

        // ✦ 商业化扣费：CMD_ASSIGNMENT_CLARIFY 派发前（finalize 确认生成）同事务扣 1 个 task_create；
        //    余额不足抛 InsufficientQuotaException；outbox 尚未写入，整事务回滚不会产生「钱扣了命令没发」。
        verlaQuotaService.consumeForAssignmentRun(VerlaQuotaContext.builder()
                .clerkUserId(conv == null ? null : conv.getUserId())
                .conversationId(s.getConversationId())
                .turnId(turn.getId())
                .sessionId(s.getId())
                .intent(intent)
                .userMessageId(turn.getUserMessageId())
                .build());

        VerlaCommandEnvelope env = buildAssignmentClarifyEnvelope(
                conv, turn, s, intent, resolvedSlots, userText,
                objectIds, reservedFields, appendAskAnswers, normalizedRequirementForm,
                entitlements.allowedOutputTypes());
        mqOutboxService.createVerlaCommand(env, commandExchange,
                VerlaCommandAction.CMD_ASSIGNMENT_CLARIFY.getCode());
        return s;
    }

    private VerlaSession spawnAssignmentRunSession(VerlaConversation conv, VerlaTurn turn,
                                                   String intent,
                                                   Map<String, Object> finalClarifyResult) {
        Map<String, Object> normalizedFinalClarifyResult = normalizeAssignmentFinalClarifyResult(finalClarifyResult);
        LocalDateTime now = LocalDateTime.now();
        VerlaSession s = VerlaSession.builder()
                .conversationId(conv == null ? turn.getConversationId() : conv.getId())
                .turnId(turn.getId())
                .kind(VerlaSessionKind.ASSIGNMENT.name())
                .featureCode(intent)
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(s);

        s.setCorrelationId(VerlaCorrelationId.of(s.getConversationId(), turn.getId(), s.getId()));
        s.setStatus(sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH).name());
        s.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(s);

        turn.setActiveSessionId(s.getId());
        turn.setAgentSessionId(s.getId());
        turn.setUpdatedAt(LocalDateTime.now());
        turn.setLastProgressAt(LocalDateTime.now());
        turnRepository.save(turn);

        EffectiveEntitlements entitlements = entitlementService.getEffectiveEntitlements(
                conv == null ? null : conv.getUserId());
        Map<String, Object> diagnostics = buildAssignmentAutoRunDiagnostics(
                finalClarifyResult,
                normalizedFinalClarifyResult,
                entitlements.allowedOutputTypes());
        log.info("[Verla] assignment auto-run entitlement check conversationId={} turnId={} sessionId={} diagnostics={}",
                turn.getConversationId(), turn.getId(), s.getId(), diagnostics);
        // 权益已在 finalize 入口判定并扣费，run 阶段不重复拦截，避免扣费后才失败。

        // ✦ 商业化：run 阶段不重复扣费，继承 finalize 阶段已绑定的 quota_ledger（保证 run 失败可退款）。
        verlaQuotaService.inheritAssignmentQuotaLedger(s.getId(), turn.getId());

        VerlaCommandEnvelope env = buildAssignmentRunEnvelope(
                conv,
                turn,
                s,
                intent,
                normalizedFinalClarifyResult,
                entitlements.allowedOutputTypes());
        mqOutboxService.createVerlaCommand(env, commandExchange,
                VerlaCommandAction.CMD_ASSIGNMENT_RUN.getCode());
        return s;
    }

    /**
     * AI 检测 / Humanizer：创建 agent session 并写 outbox（同事务），立即发往 Py。
     */
    private VerlaSession spawnCapabilitySession(VerlaConversation conv, VerlaTurn turn,
                                               String intent, Map<String, Object> resolvedSlots,
                                               VerlaCommandAction commandAction) {
        return spawnCapabilitySession(conv, turn, intent, resolvedSlots, commandAction, null);
    }

    private VerlaSession spawnCapabilitySession(VerlaConversation conv, VerlaTurn turn,
                                               String intent, Map<String, Object> resolvedSlots,
                                               VerlaCommandAction commandAction,
                                               String attachmentsJson) {
        if (turn.getAgentSessionId() != null) {
            log.info("[Verla] capability already dispatched turnId={} agentSessionId={}, skip duplicate",
                    turn.getId(), turn.getAgentSessionId());
            return sessionRepository.findById(turn.getAgentSessionId());
        }
        LocalDateTime now = LocalDateTime.now();
        VerlaSession s = VerlaSession.builder()
                .conversationId(conv == null ? turn.getConversationId() : conv.getId())
                .turnId(turn.getId())
                .kind(("SIMULATION".equals(intent)
                        ? VerlaSessionKind.SIMULATION
                        : VerlaSessionKind.ASSIGNMENT).name())
                .featureCode(intent)
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(s);

        s.setCorrelationId(VerlaCorrelationId.of(s.getConversationId(), turn.getId(), s.getId()));
        SessionStatus afterDispatch = sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH);
        s.setStatus(afterDispatch.name());
        s.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(s);

        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        if (curTurn == TurnStatus.DISPATCHING) {
            TurnStatus next = turnStateMachine.next(curTurn, TurnEvent.START_AGENT);
            turn.setStatus(next.name());
        } else {
            log.warn("[Verla] spawnCapabilitySession: turn not DISPATCHING, status={} turnId={}",
                    curTurn, turn.getId());
        }
        turn.setActiveSessionId(s.getId());
        turn.setAgentSessionId(s.getId());
        turn.setUpdatedAt(LocalDateTime.now());
        turn.setLastProgressAt(LocalDateTime.now());
        turnRepository.save(turn);

        String userText = resolveTurnUserText(turn);

        // ✦ 商业化扣费：CMD_DETECTION_RUN / CMD_HUMANIZER_RUN 派发前按总 words 一次性预扣；
        //    Plan / TASK_NAME 等其他 commandAction 不在商业化范围，跳过。
        VerlaQuotaContext qctx = VerlaQuotaContext.builder()
                .clerkUserId(conv == null ? null : conv.getUserId())
                .conversationId(s.getConversationId())
                .turnId(turn.getId())
                .sessionId(s.getId())
                .intent(intent)
                .userMessageId(turn.getUserMessageId())
                .build();
        if (commandAction == VerlaCommandAction.CMD_DETECTION_RUN) {
            verlaQuotaService.consumeForDetection(qctx, userText);
        } else if (commandAction == VerlaCommandAction.CMD_HUMANIZER_RUN) {
            verlaQuotaService.consumeForHumanizer(qctx, userText);
        }

        boolean matchedHumanizer = false;
        if (commandAction == VerlaCommandAction.CMD_DETECTION_RUN
                && conv != null && conv.getUserId() != null && !conv.getUserId().isBlank()
                && userText != null && !userText.isBlank()) {
            try {
                matchedHumanizer = humanizerDetectionMatchService
                        .matchesHumanizerHistory(conv.getUserId(), userText);
            } catch (Exception e) {
                log.warn("[Verla] humanizer match check failed turnId={}: {}",
                        turn.getId(), e.getMessage());
            }
        }

        VerlaCommandEnvelope env = buildCapabilityEnvelope(
                conv, turn, s, intent, resolvedSlots, commandAction,
                userText, matchedHumanizer, attachmentsJson);
        mqOutboxService.createVerlaCommand(env, commandExchange, commandAction.getCode());
        log.info("[Verla] dispatched {} turnId={} sessionId={} matchedHumanizer={}",
                commandAction.getCode(), turn.getId(), s.getId(), matchedHumanizer);
        return s;
    }

    private VerlaSession spawnFileChatSession(VerlaConversation conv, VerlaTurn turn,
                                              String objectId, String message) {
        LocalDateTime now = LocalDateTime.now();
        VerlaSession s = VerlaSession.builder()
                .conversationId(conv.getId())
                .turnId(turn.getId())
                .kind(VerlaSessionKind.FILE_CHAT.name())
                .featureCode("FILE_CHAT")
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(s);

        s.setCorrelationId(VerlaCorrelationId.of(s.getConversationId(), turn.getId(), s.getId()));
        s.setStatus(sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH).name());
        s.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(s);

        turn.setStatus(TurnStatus.RUNNING_AGENT.name());
        turn.setActiveSessionId(s.getId());
        turn.setAgentSessionId(s.getId());
        turn.setUpdatedAt(LocalDateTime.now());
        turn.setLastProgressAt(LocalDateTime.now());
        turnRepository.save(turn);

        VerlaCommandEnvelope env = buildFileChatEnvelope(conv, turn, s, objectId, message);
        mqOutboxService.createVerlaCommand(env, commandExchange, VerlaCommandAction.CMD_FILE_CHAT.getCode());
        return s;
    }

    private VerlaSession spawnAssignmentChatSession(VerlaConversation conv, VerlaTurn turn,
                                                    String message, List<String> artifactUids) {
        LocalDateTime now = LocalDateTime.now();
        VerlaSession s = VerlaSession.builder()
                .conversationId(conv.getId())
                .turnId(turn.getId())
                .kind(VerlaSessionKind.ASSIGNMENT_CHAT.name())
                .featureCode("ASSIGNMENT_CHAT")
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(s);

        s.setCorrelationId(VerlaCorrelationId.of(s.getConversationId(), turn.getId(), s.getId()));
        s.setStatus(sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH).name());
        s.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(s);

        turn.setStatus(TurnStatus.RUNNING_AGENT.name());
        turn.setActiveSessionId(s.getId());
        turn.setAgentSessionId(s.getId());
        turn.setUpdatedAt(LocalDateTime.now());
        turn.setLastProgressAt(LocalDateTime.now());
        turnRepository.save(turn);

        VerlaCommandEnvelope env = buildAssignmentChatEnvelope(conv, turn, s, message, artifactUids);
        mqOutboxService.createVerlaCommand(env, commandExchange,
                VerlaCommandAction.CMD_ASSIGNMENT_CHAT.getCode());
        return s;
    }

    // ==========================================================
    // helpers
    // ==========================================================

    private static boolean isRecoverableFirstSubmit(SendMessageCommand cmd) {
        String id = cmd.getClientMessageId();
        return id != null && id.length() == 60 && id.startsWith("assignment-first-submit-");
    }

    private VerlaMessage insertUserMessagePlaceholder(Long conversationId, SendMessageCommand cmd) {
        VerlaMessage m = VerlaMessage.builder()
                .conversationId(conversationId)
                .turnId(0L)
                .role("user")
                .textContent(cmd.getText())
                .attachmentsJson(cmd.getAttachmentsJson())
                .metaJson(isRecoverableFirstSubmit(cmd)
                        ? serializeJson(Map.of("assignmentFirstSubmitId", cmd.getClientMessageId())) : null)
                .createdAt(LocalDateTime.now())
                .build();
        return messageRepository.save(m);
    }

    private VerlaMessage insertFileChatUserMessagePlaceholder(Long conversationId, String objectId, String text) {
        VerlaMessage m = VerlaMessage.builder()
                .conversationId(conversationId)
                .turnId(0L)
                .role("user")
                .textContent(text)
                .metaJson(VerlaFileChatMetadataHelper.writeMessageMeta(
                        com.studyagent.service.application.verla.dto.FileChatMessageMeta.builder()
                                .scene(com.studyagent.service.application.verla.dto.FileChatMessageMeta.SCENE_FILE_CHAT)
                                .objectId(objectId)
                                .build()))
                .createdAt(LocalDateTime.now())
                .build();
        return messageRepository.save(m);
    }

    private VerlaMessage insertAssignmentChatUserMessagePlaceholder(Long conversationId, String text) {
        VerlaMessage m = VerlaMessage.builder()
                .conversationId(conversationId)
                .turnId(0L)
                .role("user")
                .textContent(text)
                .metaJson(VerlaFileChatMetadataHelper.writeMessageMeta(
                        FileChatMessageMeta.builder()
                                .scene(FileChatMessageMeta.SCENE_ASSIGNMENT_CHAT)
                                .build()))
                .createdAt(LocalDateTime.now())
                .build();
        return messageRepository.save(m);
    }

    private VerlaTurn createTurn(Long conversationId, Long userMessageId) {
        LocalDateTime now = LocalDateTime.now();
        VerlaTurn t = VerlaTurn.builder()
                .conversationId(conversationId)
                .userMessageId(userMessageId)
                .status(TurnStatus.CREATED.name())
                .completedSteps(0)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        return turnRepository.save(t);
    }

    private void recordPlanConfirmationMessage(VerlaTurn turn, String choice, String text) {
        Map<String, Object> block = new HashMap<>();
        block.put("phase", "plan_confirmation");
        block.put("choice", choice);
        if (text != null && !text.isBlank()) {
            block.put("somethingElseText", text);
        }
        VerlaMessage message = VerlaMessage.builder()
                .conversationId(turn.getConversationId())
                .turnId(turn.getId())
                .role("user")
                .textContent(text == null || text.isBlank() ? choice : text)
                .blocksJson(serializeJson(block))
                .createdAt(LocalDateTime.now())
                .build();
        messageRepository.save(message);
    }

    private void closePlanTurn(VerlaTurn turn) {
        TurnStatus curTurn = TurnStatus.valueOf(turn.getStatus());
        if (curTurn.isTerminal()) {
            return;
        }
        if (curTurn == TurnStatus.DISPATCHING || curTurn == TurnStatus.PLANNING) {
            TurnStatus nextTurn = turnStateMachine.next(curTurn, TurnEvent.PLAN_COMPLETE);
            turn.setStatus(nextTurn.name());
            turn.setEndedAt(LocalDateTime.now());
            turn.setUpdatedAt(LocalDateTime.now());
            turn.setLastProgressAt(LocalDateTime.now());
            turnRepository.save(turn);
        }
    }

    private void clearPrimaryIntent(VerlaConversation conv) {
        if (conv == null || conv.getPrimaryIntent() == null) {
            return;
        }
        conv.setPrimaryIntent(null);
        conv.setIntentLifecycle(IntentLifecycle.NONE.getDbValue());
        conv.setUpdatedAt(LocalDateTime.now());
        conversationRepository.save(conv);
        conversationRepository.incrementVersion(conv.getId());
    }

    private void markIntentCommittedOnConversation(VerlaConversation conv) {
        if (conv == null) {
            return;
        }
        conv.setIntentLifecycle(IntentLifecycle.COMMITTED.getDbValue());
        conv.setUpdatedAt(LocalDateTime.now());
        conversationRepository.save(conv);
        conversationRepository.incrementVersion(conv.getId());
    }

    private VerlaCommandEnvelope buildPlanIntentEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                         VerlaSession session, String userText,
                                                         boolean planConfirmRejected) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("userText", userText);
        payload.put("primaryIntentHint", conv.getPrimaryIntent());
        if (planConfirmRejected) {
            payload.put("planConfirmRejected", true);
        }
        payload.put("outputLanguage", resolveOutputLanguage(conv));
        payload.put("contextRef", buildContextRef(
                "/v1/internal/verla/conversations/" + conv.getId() + "/context",
                conv.getVersion()));

        return baseEnvelope(VerlaCommandAction.CMD_PLAN_INTENT, conv, turn, session)
                .payload(payload)
                .build();
    }

    private VerlaCommandEnvelope buildPlanTaskNameEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                           VerlaSession session, String userText,
                                                           String attachmentsJson) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("userText", userText != null ? userText : "");
        payload.put("outputLanguage", resolveOutputLanguage(conv));
        List<Map<String, Object>> attachments = parseUploadedAttachments(attachmentsJson);
        if (!attachments.isEmpty()) {
            payload.put("attachments", attachments);
            payload.put("objectIds", attachments.stream()
                    .map(attachment -> attachment.get("objectId"))
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .distinct()
                    .toList());
        }
        return baseEnvelope(VerlaCommandAction.CMD_PLAN_TASK_NAME, conv, turn, session)
                .payload(payload)
                .build();
    }

    private VerlaCommandEnvelope buildAssignmentInitEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                             VerlaSession session, String intent,
                                                             Map<String, Object> slots) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("agentType", intent);
        payload.put("objectIds", List.of());
        payload.put("slots", slots == null ? Map.of() : slots);
        payload.put("userText", resolveTurnUserText(turn));
        payload.put("outputLanguage", resolveOutputLanguage(conv));
        payload.put("contextRef", buildContextRef(
                "/v1/internal/verla/sessions/" + session.getId() + "/context",
                conv == null ? null : conv.getVersion()));

        return baseEnvelope(VerlaCommandAction.CMD_ASSIGNMENT_INIT, conv, turn, session)
                .payload(payload)
                .build();
    }

    private VerlaCommandEnvelope buildAssignmentDeepUnderstandingEnvelope(
            VerlaConversation conv, VerlaTurn turn, VerlaSession session,
            String intent, Map<String, Object> slots, boolean userUnderstood) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("agentType", intent);
        payload.put("objectIds", List.of());
        payload.put("slots", slots == null ? Map.of() : slots);
        payload.put("userText", resolveTurnUserText(turn));
        payload.put("userUnderstood", userUnderstood);
        payload.put("outputLanguage", resolveOutputLanguage(conv));
        payload.put("contextRef", buildContextRef(
                "/v1/internal/verla/sessions/" + session.getId() + "/context",
                conv == null ? null : conv.getVersion()));

        return baseEnvelope(VerlaCommandAction.CMD_ASSIGNMENT_DEEP_UNDERSTANDING, conv, turn, session)
                .payload(payload)
                .build();
    }

    private VerlaCommandEnvelope buildAssignmentClarifyEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                               VerlaSession session, String intent,
                                                               Map<String, Object> slots,
                                                               String userText,
                                                               List<String> objectIds,
                                                               Map<String, Object> reservedFields,
                                                               List<Map<String, Object>> appendAskAnswers,
                                                               Map<String, Object> requirementForm,
                                                               Set<String> allowedOutputTypes) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("agentType", intent);
        payload.put("objectIds", objectIds == null ? List.of() : objectIds);
        payload.put("slots", slots == null ? Map.of() : slots);
        if (userText != null && !userText.isBlank()) {
            payload.put("userText", userText);
        } else {
            payload.put("userText", "");
        }
        payload.put("reservedFields", reservedFields == null ? Map.of() : reservedFields);
        payload.put("appendAskAnswers", appendAskAnswers == null ? List.of() : appendAskAnswers);
        if (requirementForm != null) {
            payload.put("requirementForm", requirementForm);
        }
        payload.put("allowedOutputTypes", allowedOutputTypes == null ? List.of() : List.copyOf(allowedOutputTypes));
        payload.put("outputLanguage", resolveAssignmentCommandOutputLanguage(conv));
        payload.put("contextRef", buildContextRef(
                "/v1/internal/verla/sessions/" + session.getId() + "/context",
                conv == null ? null : conv.getVersion()));

        return baseEnvelope(VerlaCommandAction.CMD_ASSIGNMENT_CLARIFY, conv, turn, session)
                .payload(payload)
                .build();
    }

    private VerlaCommandEnvelope buildCapabilityEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                        VerlaSession session, String intent,
                                                        Map<String, Object> slots,
                                                        VerlaCommandAction action,
                                                        String userMessageText,
                                                        boolean matchedHumanizer,
                                                        String attachmentsJson) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("agentType", intent);
        payload.put("slots", slots == null ? Map.of() : slots);
        if (userMessageText != null && !userMessageText.isBlank()) {
            payload.put("userText", userMessageText.trim());
        }
        if (attachmentsJson != null && !attachmentsJson.isBlank()) {
            payload.put("attachmentsJson", attachmentsJson);
        }
        if (action == VerlaCommandAction.CMD_DETECTION_RUN && matchedHumanizer) {
            payload.put("matchedHumanizer", true);
        }
        payload.put("outputLanguage", resolveOutputLanguage(conv));
        payload.put("contextRef", buildContextRef(
                "/v1/internal/verla/sessions/" + session.getId() + "/context",
                conv == null ? null : conv.getVersion()));

        return baseEnvelope(action, conv, turn, session)
                .payload(payload)
                .build();
    }

    private VerlaCommandEnvelope buildFileChatEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                       VerlaSession session, String objectId, String message) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("objectId", objectId);
        payload.put("message", message);
        // 当前轮用户消息 ID：Py 拉取文件对话历史时以此为 before 游标，排除刚落库的本轮提问，避免重复 hydrate。
        if (turn.getUserMessageId() != null) {
            payload.put("userMessageId", turn.getUserMessageId());
        }
        payload.put("outputLanguage", resolveOutputLanguage(conv));
        payload.put("contextRef", buildContextRef(
                "/v1/internal/verla/sessions/" + session.getId() + "/context",
                conv == null ? null : conv.getVersion()));

        return baseEnvelope(VerlaCommandAction.CMD_FILE_CHAT, conv, turn, session)
                .payload(payload)
                .build();
    }

    private VerlaCommandEnvelope buildAssignmentChatEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                             VerlaSession session, String message,
                                                             List<String> artifactUids) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("message", message);
        // 用户显式选中 / Java 解析的默认 artifact 集合（空 = 最近一次 assignment 产物，已在 Java 解析）。
        payload.put("artifactUids", artifactUids == null ? List.of() : artifactUids);
        // 本轮用户消息 ID：Py 拉取隔离的 assignment-chat 历史时以此为 before 游标，排除本轮提问。
        if (turn.getUserMessageId() != null) {
            payload.put("userMessageId", turn.getUserMessageId());
        }
        payload.put("outputLanguage", resolveOutputLanguage(conv));
        payload.put("contextRef", buildContextRef(
                "/v1/internal/verla/sessions/" + session.getId() + "/context",
                conv == null ? null : conv.getVersion()));

        return baseEnvelope(VerlaCommandAction.CMD_ASSIGNMENT_CHAT, conv, turn, session)
                .payload(payload)
                .build();
    }

    private VerlaCommandEnvelope buildAssignmentChatCancelEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                                   VerlaSession session) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("sessionId", session.getId());
        payload.put("turnId", turn.getId());

        return baseEnvelope(VerlaCommandAction.CMD_ASSIGNMENT_CHAT_CONTROL_CANCEL, conv, turn, session)
                .payload(payload)
                .build();
    }

    private VerlaCommandEnvelope buildAgentRunCancelEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                             VerlaSession session,
                                                             VerlaCommandAction action) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("sessionId", session.getId());
        payload.put("turnId", turn.getId());

        return baseEnvelope(action, conv, turn, session)
                .payload(payload)
                .build();
    }

    private VerlaCommandEnvelope buildAssignmentRunEnvelope(VerlaConversation conv, VerlaTurn turn,
                                                           VerlaSession session, String intent,
                                                           Map<String, Object> finalClarifyResult,
                                                           Set<String> allowedOutputTypes) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("agentType", intent);
        payload.put("requirementForm", finalClarifyResult.getOrDefault("requirementForm", Map.of()));
        payload.put("reservedFields", finalClarifyResult.getOrDefault("reservedFields", Map.of()));
        payload.put("appendAskAnswers", finalClarifyResult.getOrDefault("appendAskAnswers", List.of()));
        payload.put("requirementUnderstanding",
                finalClarifyResult.getOrDefault("requirementUnderstanding", ""));
        payload.put("allowedOutputTypes", allowedOutputTypes == null ? List.of() : List.copyOf(allowedOutputTypes));
        payload.put("outputLanguage", resolveAssignmentCommandOutputLanguage(conv));
        payload.put("contextRef", buildContextRef(
                "/v1/internal/verla/sessions/" + session.getId() + "/context",
                conv == null ? null : conv.getVersion()));

        return baseEnvelope(VerlaCommandAction.CMD_ASSIGNMENT_RUN, conv, turn, session)
                .payload(payload)
                .build();
    }

    /** 本轮用户输入正文（Humanizer/检测等在 Py 侧优先读 payload.userText，避免强依赖 internal context）。 */
    private String resolveTurnUserText(VerlaTurn turn) {
        if (turn.getUserMessageId() == null) {
            return "";
        }
        VerlaMessage m = messageRepository.findById(turn.getUserMessageId());
        if (m == null || m.getTextContent() == null) {
            return "";
        }
        return m.getTextContent().trim();
    }

    /**
     * 解析 conversation 的 Agent 输出语言偏好；conv 为 null 时回退 english（保持现状）。
     */
    private String resolveOutputLanguage(VerlaConversation conv) {
        if (conv == null) {
            return OutputLanguage.ENGLISH.getValue();
        }
        return conversationService.resolveOutputLanguage(conv);
    }

    /** assignment 后续命令：优先 init 预测值，缺失时回退会话 outputLanguage。 */
    private String resolveAssignmentCommandOutputLanguage(VerlaConversation conv) {
        String predicted = conversationService.resolveAssignmentPredictedOutputLanguage(conv);
        if (predicted != null && !predicted.isBlank()) {
            return predicted;
        }
        return resolveOutputLanguage(conv);
    }

    private VerlaCommandEnvelope.VerlaCommandEnvelopeBuilder baseEnvelope(
            VerlaCommandAction action, VerlaConversation conv, VerlaTurn turn, VerlaSession s) {
        return VerlaCommandEnvelope.builder()
                .schemaVersion(1)
                .messageId("cmd-" + UUID.randomUUID())
                .correlationId(s.getCorrelationId())
                .orderingKey(VerlaCorrelationId.orderingKey(s.getId()))
                .action(action.getCode())
                .timestamp(Instant.now())
                .producer(VerlaProducerInfo.builder()
                        .service(PRODUCER_SERVICE)
                        .instanceId(INSTANCE_ID)
                        .build())
                .conversation(VerlaConversationRef.builder()
                        .conversationId(s.getConversationId())
                        .userId(conv == null ? null : conv.getUserId())
                        .build())
                .turn(VerlaTurnRef.builder()
                        .turnId(turn.getId())
                        .build())
                .session(VerlaSessionRef.builder()
                        .sessionId(s.getId())
                        .kind(VerlaSessionKind.valueOf(s.getKind()))
                        .feature(s.getFeatureCode())
                        .build());
    }

    private String buildPlanResultJson(String intent, Map<String, Object> slots) {
        Map<String, Object> map = new HashMap<>();
        map.put("intent", intent);
        map.put("slots", slots);
        return serializeJson(map);
    }

    private Map<String, Object> parseSlotsJson(String slotsJson) {
        if (slotsJson == null || slotsJson.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(slotsJson, MAP_STRING_OBJECT);
        } catch (Exception e) {
            log.warn("[Verla] resolved slots json parse failed: {}", e.getMessage());
            return Map.of();
        }
    }

    private static List<String> extractStringList(Object raw) {
        if (!(raw instanceof List<?> values)) {
            return List.of();
        }
        return values.stream()
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .filter(value -> !value.isBlank())
                .toList();
    }

    private List<Map<String, Object>> parseUploadedAttachments(String attachmentsJson) {
        if (attachmentsJson == null || attachmentsJson.isBlank()) {
            return List.of();
        }
        try {
            List<Object> rawAttachments = objectMapper.readValue(attachmentsJson, LIST_OBJECT);
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object raw : rawAttachments) {
                Map<String, Object> attachment = normalizeUploadedAttachment(raw);
                if (!attachment.isEmpty()) {
                    result.add(attachment);
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("[Verla] attachments json parse failed for task name command: {}", e.getMessage());
            return List.of();
        }
    }

    private Map<String, Object> normalizeUploadedAttachment(Object raw) {
        if (raw instanceof String objectId && !objectId.isBlank()) {
            return Map.of("objectId", objectId);
        }
        if (!(raw instanceof Map<?, ?> rawMap)) {
            return Map.of();
        }

        Map<String, Object> attachment = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (entry.getKey() instanceof String key && entry.getValue() != null) {
                attachment.put(key, entry.getValue());
            }
        }

        String objectId = firstNonBlank(
                stringValue(attachment.get("objectId")),
                stringValue(attachment.get("sourceObjectId")));
        if (objectId == null) {
            return Map.of();
        }
        attachment.put("objectId", objectId);
        return attachment;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private Map<String, Object> findLatestFinalClarifyResult(VerlaTurn turn) {
        List<VerlaSession> sessions = sessionRepository.findByTurn(turn.getId());
        for (int i = sessions.size() - 1; i >= 0; i--) {
            VerlaSession session = sessions.get(i);
            if (!VerlaSessionKind.ASSIGNMENT.name().equals(session.getKind())) {
                continue;
            }
            Map<String, Object> result = parseSlotsJson(session.getResultJson());
            if (Boolean.TRUE.equals(result.get("isReadyForGeneration"))) {
                return result;
            }
        }
        return Map.of();
    }

    /**
     * 锁定值优先：finalize 用户提交的 {@code deliverable_language} 覆盖 DU/clarify 预测值。
     *
     * <p>DU 预测的交付语言随 clarify 结果进 {@code requirementForm}；用户提交后锁定值留在
     * finalize 用户消息的 blocks_json 里。Python 的 clarify 通常会把提交值合并回结果，但 Java
     * 不依赖这层回显：老版本 Python 只回显预测值时，锁定值仍必须随最终 assignment command 下发。
     * 旧客户端/旧 payload 不带该字段时原样返回，保持既有 {@code output_language} 行为。
     */
    private Map<String, Object> applyLockedDeliverableLanguage(VerlaTurn turn,
                                                               Map<String, Object> finalClarifyResult) {
        String lockedLanguage = findLockedDeliverableLanguage(turn);
        if (lockedLanguage == null) {
            return finalClarifyResult;
        }
        Map<String, Object> lockedResult = new LinkedHashMap<>(finalClarifyResult);
        Map<String, Object> requirementForm =
                new LinkedHashMap<>(castMap(finalClarifyResult.get("requirementForm")));
        requirementForm.remove("deliverableLanguage");
        requirementForm.put(DELIVERABLE_LANGUAGE_KEY, lockedLanguage);
        lockedResult.put("requirementForm", requirementForm);
        return lockedResult;
    }

    /**
     * 从本 turn 的 finalize 用户消息里取用户锁定的交付语言；没有提交或字段缺失时返回 null。
     */
    private String findLockedDeliverableLanguage(VerlaTurn turn) {
        VerlaMessage submission = messageRepository.findUserFinalizeByTurnForUpdate(turn.getId());
        if (submission == null || submission.getBlocksJson() == null
                || submission.getBlocksJson().isBlank()) {
            return null;
        }
        Map<String, Object> submittedForm =
                castMap(parseSlotsJson(submission.getBlocksJson()).get("requirementForm"));
        for (String key : DELIVERABLE_LANGUAGE_KEYS) {
            Object value = submittedForm.get(key);
            if (value instanceof String text && !text.isBlank()) {
                return text.trim();
            }
        }
        return null;
    }

    /**
     * 取本 turn 最近一次识别（deep_understanding / clarify）产出的 requirementForm。
     * finalize 请求只回传表单字段，deliverable_count 等推断字段只存在于该结果里。
     */
    private Map<String, Object> findLatestInferredRequirementForm(VerlaTurn turn) {
        List<VerlaSession> sessions = sessionRepository.findByTurn(turn.getId());
        for (int i = sessions.size() - 1; i >= 0; i--) {
            VerlaSession session = sessions.get(i);
            if (!VerlaSessionKind.ASSIGNMENT.name().equals(session.getKind())) {
                continue;
            }
            Map<String, Object> result = parseSlotsJson(session.getResultJson());
            Map<String, Object> requirementForm = castMap(result.get("requirementForm"));
            if (!requirementForm.isEmpty()) {
                return requirementForm;
            }
        }
        return Map.of();
    }

    private Map<String, Object> mergeRequirementFormWithInferred(VerlaTurn turn,
                                                                 Map<String, Object> requirementForm,
                                                                 Map<String, Object> reservedFields) {
        Map<String, Object> merged = new LinkedHashMap<>(findLatestInferredRequirementForm(turn));
        if (requirementForm != null) {
            merged.putAll(requirementForm);
        }
        if (reservedFields != null) {
            merged.putAll(reservedFields);
        }
        return merged;
    }

    private static boolean isAssignmentIntent(String intent) {
        if (intent == null) {
            return false;
        }
        String normalized = intent.trim()
                .toUpperCase()
                .replace('-', '_')
                .replace(' ', '_');
        return "ASSIGNMENT".equals(normalized) || "CREATE_ASSIGNMENT".equals(normalized);
    }

    private static boolean isAiDetectionIntent(String intent) {
        if (intent == null) {
            return false;
        }
        String normalized = intent.trim()
                .toUpperCase()
                .replace('-', '_')
                .replace(' ', '_');
        return "AI_DETECTION".equals(normalized);
    }

    private static boolean isAiHumanizerIntent(String intent) {
        if (intent == null) {
            return false;
        }
        String normalized = intent.trim()
                .toUpperCase()
                .replace('-', '_')
                .replace(' ', '_');
        return "AI_HUMANIZER".equals(normalized);
    }

    /**
     * forceIntent 派发 capability 时是否更新 conversation.primaryIntent。
     * Detection/Humanizer 在同一 conversation 内交叉调用时保留原始任务类型（Dashboard 列表依赖 primaryIntent）。
     */
    static boolean shouldOverwritePrimaryIntent(String existingPrimaryIntent, String incomingIntent) {
        if (incomingIntent == null || incomingIntent.isBlank()) {
            return false;
        }
        if (existingPrimaryIntent == null || existingPrimaryIntent.isBlank()) {
            return true;
        }
        if (incomingIntent.equals(existingPrimaryIntent)) {
            return false;
        }
        if (isAiDetectionIntent(existingPrimaryIntent) && isAiHumanizerIntent(incomingIntent)) {
            return false;
        }
        if (isAiHumanizerIntent(existingPrimaryIntent) && isAiDetectionIntent(incomingIntent)) {
            return false;
        }
        return true;
    }

    private String serializeJson(Object obj) {
        if (obj == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            log.warn("[Verla] json serialize failed: {}", e.getMessage());
            throw new BusinessException(ApiCode.INTERNAL_ERROR, "json serialize failed");
        }
    }

    private static Map<String, Object> normalizeAssignmentFinalClarifyResult(Map<String, Object> result) {
        if (result == null || result.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> normalized = new HashMap<>(result);
        // Run path: trust clarify's structured deliverable_count verbatim.
        normalized.put("requirementForm", normalizeAssignmentRequirementForm(
                castMap(normalized.get("requirementForm")),
                castMap(normalized.get("reservedFields")),
                castListOfMaps(normalized.get("appendAskAnswers")),
                normalized.get("requirementUnderstanding") instanceof String text ? text : null));
        return normalized;
    }

    private static Map<String, Object> safeNormalizeAssignmentFinalClarifyResult(Map<String, Object> result) {
        try {
            return normalizeAssignmentFinalClarifyResult(result);
        } catch (RuntimeException ex) {
            return Map.of(
                    "requirementForm", castMap(result == null ? null : result.get("requirementForm")));
        }
    }

    private static Map<String, Object> buildAssignmentAutoRunDiagnostics(
            Map<String, Object> rawFinalClarifyResult,
            Map<String, Object> normalizedFinalClarifyResult,
            Set<String> allowedOutputTypes) {
        Map<String, Object> rawRequirementForm = castMap(rawFinalClarifyResult == null
                ? null
                : rawFinalClarifyResult.get("requirementForm"));
        Map<String, Object> normalizedRequirementForm = castMap(normalizedFinalClarifyResult.get("requirementForm"));
        Map<String, Object> diagnostics = new LinkedHashMap<>();
        diagnostics.put("rawDeliverableCount", summarizeDeliverableCount(
                castMap(rawRequirementForm.get("deliverable_count"))));
        diagnostics.put("normalizedDeliverableCount", summarizeDeliverableCount(
                castMap(normalizedRequirementForm.get("deliverable_count"))));
        diagnostics.put("inferredOutputTypes", List.of());
        diagnostics.put("requestedOutputTypes", requestedAssignmentOutputTypes(normalizedRequirementForm).stream().sorted().toList());
        diagnostics.put("allowedOutputTypes", allowedOutputTypes == null
                ? List.of()
                : allowedOutputTypes.stream().sorted().toList());
        return diagnostics;
    }

    private static Map<String, Object> summarizeDeliverableCount(Map<String, Object> deliverableCount) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("markdown", intValue(deliverableCount.get("markdown")));
        summary.put("ppt", intValue(deliverableCount.get("ppt")));
        summary.put("code", intValue(deliverableCount.get("code")));
        return summary;
    }

    private static Set<String> requestedAssignmentOutputTypes(Map<String, Object> requirementForm) {
        Map<String, Object> deliverableCount = castMap(requirementForm == null
                ? null
                : requirementForm.get("deliverable_count"));
        Set<String> requested = new LinkedHashSet<>();
        if (intValue(deliverableCount.get("markdown")) > 0) {
            requested.add("writing");
        }
        if (intValue(deliverableCount.get("ppt")) > 0) {
            requested.add("ppt");
        }
        if (intValue(deliverableCount.get("code")) > 0) {
            requested.add("coding");
        }
        return requested.isEmpty() ? Set.of("writing") : requested;
    }

    private static Map<String, Object> buildAssignmentAutoRunFailureBlock(RuntimeException ex,
                                                                          Map<String, Object> diagnostics) {
        Map<String, Object> errorBlock = new LinkedHashMap<>();
        errorBlock.put("eventType", "ASSIGNMENT_FAILED");
        errorBlock.put("runStatus", "failed");
        errorBlock.put("failureStage", "assignment_auto_run_setup");
        errorBlock.put("diagnostics", diagnostics);
        errorBlock.put("role", "assistant");
        String reply = "Assignment setup failed before the workflow started. Please review the requested output type and try again.";
        errorBlock.put("errorMessage", reply);
        errorBlock.put("message", reply);
        if (ex instanceof BusinessException businessException) {
            errorBlock.put("code", businessException.getCode());
            if (businessException.getData() != null) {
                errorBlock.put("data", businessException.getData());
            }
        }
        if (ex.getMessage() != null && !ex.getMessage().isBlank()) {
            errorBlock.put("internalErrorMessage", ex.getMessage());
        }
        return errorBlock;
    }

    /**
     * Normalize an assignment requirement form's {@code deliverable_count}.
     *
     * <p>The structured {@code deliverable_count} is the sole source of assignment output type.
     * Java deliberately avoids keyword inference over free-form prose; Python's clarify form
     * exposes an explicit output-type selector and the frontend submits it back as this field.
     */
    private static Map<String, Object> normalizeAssignmentRequirementForm(
            Map<String, Object> requirementForm,
            Map<String, Object> reservedFields,
            List<Map<String, Object>> appendAskAnswers,
            String requirementUnderstanding) {
        Map<String, Object> normalized = requirementForm == null ? new HashMap<>() : new HashMap<>(requirementForm);
        Map<String, Object> deliverableCount = castMutableMap(normalized.get("deliverable_count"));
        putDeliverableCountFloor(deliverableCount, "markdown", 0);
        putDeliverableCountFloor(deliverableCount, "ppt", 0);
        putDeliverableCountFloor(deliverableCount, "code", 0);
        normalized.put("deliverable_count", deliverableCount);
        if (!normalized.containsKey(DELIVERABLE_LANGUAGE_KEY)
                && normalized.get("deliverableLanguage") instanceof String text
                && !text.isBlank()) {
            normalized.put(DELIVERABLE_LANGUAGE_KEY, text.trim());
        }
        normalized.remove("deliverableLanguage");
        return normalized;
    }

    private static void putDeliverableCountFloor(Map<String, Object> deliverableCount, String key, int floor) {
        deliverableCount.put(key, Math.max(intValue(deliverableCount.get(key)), floor));
    }

    private static int intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static Map<String, Object> normalizeDeepUnderstandingResult(Map<String, Object> result) {
        if (result == null) {
            return Map.of();
        }
        Map<String, Object> normalized = new HashMap<>(result);
        normalized.put("requirementForm", normalizeAssignmentRequirementForm(
                castMap(normalized.get("requirementForm")),
                Map.of(),
                List.of(),
                null));

        if (normalized.get("ready") instanceof Boolean) {
            return normalized;
        }
        Boolean ready = coerceBoolean(normalized.get("ready"));
        if (ready != null) {
            normalized.put("ready", ready);
        }
        return normalized;
    }

    private static Map<String, Object> withoutTopLevelStage(Map<String, Object> result) {
        if (result == null || result.isEmpty() || !result.containsKey("stage")) {
            return result;
        }
        Map<String, Object> sanitized = new HashMap<>(result);
        sanitized.remove("stage");
        return sanitized;
    }

    private static Map<String, Object> withEventTypeWithoutStage(
            Map<String, Object> result, String eventType) {
        Map<String, Object> sanitized = result == null ? new HashMap<>() : new HashMap<>(result);
        sanitized.remove("stage");
        sanitized.putIfAbsent("eventType", eventType);
        return sanitized;
    }

    private static Map<String, Object> withEventTypeWithoutStageForFrontend(
            Map<String, Object> result, String eventType) {
        return VerlaFrontendPayloadSanitizer.sanitize(eventType, withEventTypeWithoutStage(result, eventType));
    }

    private Map<String, Object> buildAssignmentChatAssistantBlocks(
            Map<String, Object> result, Long turnId) {
        Map<String, Object> blocks = new LinkedHashMap<>(
                withEventTypeWithoutStageForFrontend(result, "ASSIGNMENT_CHAT_COMPLETED"));
        VerlaArtifactEditProposal proposal =
                artifactEditProposalRepository == null ? null
                        : artifactEditProposalRepository.findLatestByTurnId(turnId);
        if (proposal == null) {
            return blocks;
        }

        List<Map<String, Object>> targets = mergeProposalTargetsWithChanges(proposal);
        Map<String, Object> proposalBlock = new LinkedHashMap<>();
        proposalBlock.put("state", VerlaArtifactEditProposal.STATE_GENERATING.equals(proposal.getState())
                ? "generating" : "reviewing");
        proposalBlock.put("proposalId", proposal.getProposalId());
        proposalBlock.put("conversationId", proposal.getConversationId());
        proposalBlock.put("targets", targets);
        blocks.put("artifactEditProposal", proposalBlock);
        blocks.putIfAbsent("proposalId", proposal.getProposalId());
        blocks.putIfAbsent("targets", targets);
        return blocks;
    }

    /**
     * Serializes assignment-chat assistant blocks, truncating oversized review hunks
     * before persistence (task 1.5; design "截断超大 hunk，与 attachment truncate 同策略").
     * <p>
     * Common case serializes once. Only when the payload exceeds {@link #MAX_BLOCKS_JSON_BYTES}
     * do we shrink {@code artifactEditProposal.targets[].changes[].originalText/proposedText}
     * — never the hunk identity fields ({@code id}/{@code anchor}/{@code displayAnchor}), so
     * commit semantics and display re-anchoring stay intact.
     */
    @SuppressWarnings("unchecked")
    private String serializeAssignmentChatBlocks(Map<String, Object> blocks) {
        String json = serializeJson(blocks);
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length <= MAX_BLOCKS_JSON_BYTES) {
            return json;
        }

        List<Map<String, Object>> targets = proposalTargets(blocks);
        // 第 1 级：逐 hunk 截 originalText / proposedText 文本体，保身份。
        for (Map<String, Object> target : targets) {
            if (target.get("changes") instanceof List<?> hunks) {
                for (Object h : hunks) {
                    if (h instanceof Map) {
                        Map<String, Object> hunk = (Map<String, Object>) h;
                        truncateHunkField(hunk, "originalText");
                        truncateHunkField(hunk, "proposedText");
                    }
                }
            }
        }
        if (!targets.isEmpty()) {
            blocks.put("blocksTruncated", true);
        }

        json = serializeJson(blocks);
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length <= MAX_BLOCKS_JSON_BYTES) {
            return json;
        }

        // 第 2 级：病态多 hunk，截完仍超预算 → 丢 changes 体，留 target 头与计数。
        for (Map<String, Object> target : targets) {
            if (target.get("changes") instanceof List<?> hunks) {
                target.put("changesCount", hunks.size());
                target.put("changes", List.of());
                target.put("changesTruncated", true);
            }
        }
        return serializeJson(blocks);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> proposalTargets(Map<String, Object> blocks) {
        if (blocks.get("artifactEditProposal") instanceof Map<?, ?> proposal
                && proposal.get("targets") instanceof List<?> targets) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object t : targets) {
                if (t instanceof Map) {
                    out.add((Map<String, Object>) t);
                }
            }
            return out;
        }
        return List.of();
    }

    private static void truncateHunkField(Map<String, Object> hunk, String key) {
        if (hunk.get(key) instanceof String text && text.length() > MAX_HUNK_TEXT_CHARS) {
            hunk.put(key, text.substring(0, MAX_HUNK_TEXT_CHARS) + HUNK_TRUNCATED_TAIL);
            hunk.put(key + "Truncated", true);
            hunk.put(key + "Length", text.length());
        }
    }

    private List<Map<String, Object>> mergeProposalTargetsWithChanges(VerlaArtifactEditProposal proposal) {
        List<Map<String, Object>> targets = readJsonListOfMaps(proposal.getTargetsJson());
        Map<String, Object> changesByUid = readJsonMapObject(proposal.getChangesJson());
        if (targets.isEmpty() || changesByUid.isEmpty()) {
            return targets;
        }
        List<Map<String, Object>> merged = new ArrayList<>();
        for (Map<String, Object> target : targets) {
            Map<String, Object> next = new LinkedHashMap<>(target);
            Object uid = next.get("artifactUid");
            if (uid != null && !next.containsKey("changes")) {
                Object changes = changesByUid.get(String.valueOf(uid));
                if (changes != null) {
                    next.put("changes", changes);
                }
            }
            merged.add(next);
        }
        return merged;
    }

    private List<Map<String, Object>> readJsonListOfMaps(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private Map<String, Object> readJsonMapObject(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, MAP_STRING_OBJECT);
        } catch (Exception e) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return Map.of();
    }

    private static Map<String, Object> castMutableMap(Object value) {
        return new HashMap<>(castMap(value));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castListOfMaps(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        return list.stream()
                .filter(Map.class::isInstance)
                .map(item -> (Map<String, Object>) item)
                .toList();
    }

    private static Boolean coerceBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof String text) {
            String normalized = text.trim().toLowerCase(Locale.ROOT);
            if (List.of("yes", "true", "1").contains(normalized)) {
                return true;
            }
            if (List.of("no", "false", "0").contains(normalized)) {
                return false;
            }
        }
        return null;
    }

    /** Py ASSIGNMENT_COMPLETED / AGENT_COMPLETED 等 payload 中可作为对用户可见回复的字段 */
    private static String extractAssistantReply(Map<String, Object> result) {
        if (result == null || result.isEmpty()) {
            return null;
        }
        String[] keys = {"finalResult", "summary", "answer", "text", "message", "content"};
        for (String key : keys) {
            Object v = result.get(key);
            if (v instanceof String s && !s.isBlank()) {
                if ("finalResult".equals(key) && isLargeGeneratedArtifactResult(result, s)) {
                    return GENERATED_ARTIFACT_READY_TEXT;
                }
                return truncateAssistantTextContent(s);
            }
        }
        return null;
    }

    private static String extractFileChatAssistantReply(Map<String, Object> result) {
        if (result != null) {
            Object finalText = result.get("finalText");
            if (finalText instanceof String text && !text.isBlank()) {
                return truncateAssistantTextContent(text);
            }
        }
        return extractAssistantReply(result);
    }

    private static String extractFailureReply(Map<String, Object> result) {
        if (result != null) {
            Object errorMessage = result.get("errorMessage");
            if (errorMessage instanceof String text && !text.isBlank()) {
                return truncateAssistantTextContent(text);
            }
        }
        return extractAssistantReply(result);
    }

    private static String resolveMessageRole(Map<String, Object> payload) {
        if (payload == null) {
            return "assistant";
        }
        Object value = payload.get("role");
        if (!(value instanceof String role) || role.isBlank()) {
            return "assistant";
        }
        String normalized = role.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "user", "assistant", "system", AGENT_WORKFORCE_ROLE -> normalized;
            default -> "assistant";
        };
    }

    private void persistAgentWorkforceCompletionMessage(VerlaTurn turn, Long agentSessionId) {
        VerlaMessage workforceStatus = VerlaMessage.builder()
                .conversationId(turn.getConversationId())
                .turnId(turn.getId())
                .role(AGENT_WORKFORCE_ROLE)
                .sourceSessionId(agentSessionId)
                .textContent(AGENT_WORKFORCE_COMPLETED_TEXT)
                .createdAt(LocalDateTime.now())
                .build();
        messageRepository.save(workforceStatus);
    }

    private String resolveFileChatObjectId(VerlaTurn turn, Map<String, Object> result) {
        String fromPayload = stringValue(result == null ? null : result.get("objectId"));
        if (fromPayload != null && !fromPayload.isBlank()) {
            return fromPayload;
        }
        if (turn != null && turn.getUserMessageId() != null) {
            VerlaMessage userMessage = messageRepository.findById(turn.getUserMessageId());
            FileChatMessageMeta meta = userMessage == null ? null
                    : VerlaFileChatMetadataHelper.readMessageMeta(userMessage.getMetaJson());
            if (meta != null && meta.getObjectId() != null && !meta.getObjectId().isBlank()) {
                return meta.getObjectId();
            }
        }
        if (turn == null) {
            return null;
        }
        return stringValue(parseSlotsJson(turn.getResolvedSlotsJson()).get("objectId"));
    }

    private static String stringValue(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }

    private static Map<String, Object> sanitizeAssistantBlocks(Map<String, Object> result) {
        Map<String, Object> sanitized = withoutTopLevelStage(result);
        if (sanitized == null || sanitized.isEmpty()) {
            return sanitized;
        }
        Object finalResult = sanitized.get("finalResult");
        if (!(finalResult instanceof String text)
                || !isLargeGeneratedArtifactResult(sanitized, text)) {
            return sanitized;
        }

        sanitized = new HashMap<>(sanitized);
        sanitized.put("finalResult", GENERATED_ARTIFACT_READY_TEXT);
        sanitized.put("finalResultTruncated", true);
        sanitized.put("finalResultLength", text.length());
        return sanitized;
    }

    private static boolean isLargeGeneratedArtifactResult(Map<String, Object> result, String value) {
        if (value == null || value.length() <= MAX_ASSISTANT_TEXT_CONTENT_CHARS) {
            return false;
        }
        return result != null && (result.containsKey("artifactPaths")
                || result.containsKey("primaryArtifactUid")
                || result.containsKey("artifactUids"));
    }

    private static String truncateAssistantTextContent(String value) {
        if (value == null || value.length() <= MAX_ASSISTANT_TEXT_CONTENT_CHARS) {
            return value;
        }
        return value.substring(0, MAX_ASSISTANT_TEXT_CONTENT_CHARS)
                + "\n\n[Truncated. View the generated artifact for the full result.]";
    }

    private static String extractClarifyText(Map<String, Object> clarifyBlock) {
        if (clarifyBlock == null) {
            return null;
        }
        Object q = clarifyBlock.get("question");
        return q == null ? null : q.toString();
    }

    private static String normalizeClarifyChoice(String userChoice) {
        if (userChoice == null || userChoice.isBlank()) {
            return null;
        }
        if ("generateion".equals(userChoice)) {
            return "generation";
        }
        if ("deep_understanding".equals(userChoice) || "generation".equals(userChoice)) {
            return userChoice;
        }
        return null;
    }

    private String buildClarifyUserMessageText(String userChoice, String text,
                                               Map<String, Object> reservedFields,
                                               List<Map<String, Object>> appendAskAnswers) {
        return buildClarifyUserMessageText(userChoice, text, reservedFields, appendAskAnswers, null);
    }

    private static String buildContinueClarifyUserMessageText(String normalizedChoice, String text) {
        if ("generation".equals(normalizedChoice)) {
            return ASSIGNMENT_START_YES_TEXT;
        }
        if ("deep_understanding".equals(normalizedChoice) && "no".equalsIgnoreCase(text)) {
            return ASSIGNMENT_START_NO_TEXT;
        }
        return text == null ? "" : text;
    }

    private String buildClarifyUserMessageText(String userChoice, String text,
                                               Map<String, Object> reservedFields,
                                               List<Map<String, Object>> appendAskAnswers,
                                               Map<String, Object> requirementForm) {
        StringBuilder sb = new StringBuilder();

        // requirementForm is the primary form data; fall back to reservedFields when absent
        Map<String, Object> formFields = (requirementForm != null && !requirementForm.isEmpty())
                ? requirementForm : reservedFields;

        if (formFields != null && !formFields.isEmpty()) {
            sb.append("[Assignment Details]\n");
            formFields.forEach((key, value) -> {
                String v = (value == null || value.toString().isBlank()) ? "" : value.toString();
                sb.append(toFieldLabel(key)).append(": ").append(v).append("\n");
            });
        }

        if (appendAskAnswers != null && !appendAskAnswers.isEmpty()) {
            if (!sb.isEmpty()) sb.append("\n");
            sb.append("[Follow-up Answers]\n");
            for (int i = 0; i < appendAskAnswers.size(); i++) {
                Map<String, Object> qa = appendAskAnswers.get(i);
                String question = String.valueOf(qa.getOrDefault("question", "")).trim();
                String answer = String.valueOf(qa.getOrDefault("answer", "")).trim();
                if (!question.isEmpty() || !answer.isEmpty()) {
                    sb.append("Q: ").append(question).append("\n");
                    sb.append("A: ").append(answer.isEmpty() ? "(no answer)" : answer).append("\n");
                    if (i < appendAskAnswers.size() - 1) sb.append("\n");
                }
            }
        }

        if (sb.isEmpty()) {
            return "Continue assignment generation.";
        }
        return sb.toString().trim();
    }

    private static List<Map<String, Object>> normalizeAppendAskAnswers(List<Map<String, Object>> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        return raw.stream().map(qa -> {
            Map<String, Object> normalized = new HashMap<>(qa);
            if (!normalized.containsKey("answer") || normalized.get("answer") == null) {
                normalized.put("answer", "");
            }
            return normalized;
        }).toList();
    }

    private static String toFieldLabel(String fieldId) {
        if (fieldId == null || fieldId.isBlank()) return fieldId;
        return Arrays.stream(fieldId.split("[_\\-]"))
                .filter(w -> !w.isEmpty())
                .map(w -> Character.toUpperCase(w.charAt(0)) + w.substring(1).toLowerCase(Locale.ROOT))
                .collect(Collectors.joining(" "));
    }

    private static Map<String, Object> buildContextRef(String endpoint, Long convVersion) {
        Map<String, Object> ref = new HashMap<>();
        ref.put("type", "internal-rpc");
        ref.put("endpoint", endpoint);
        if (convVersion != null) {
            ref.put("convVersion", convVersion);
        }
        return ref;
    }

    private static void refreshConversationVersion(VerlaConversation conv, Long latestVersion) {
        if (conv != null && latestVersion != null) {
            conv.setVersion(latestVersion);
        }
    }

    private void publishAssignmentRunSlotReleased(Long sessionId) {
        if (sessionId == null) {
            return;
        }
        eventPublisher.publishEvent(new AssignmentRunSlotReleasedEvent(this, sessionId));
    }

    private static String resolveHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown-host";
        }
    }
}
