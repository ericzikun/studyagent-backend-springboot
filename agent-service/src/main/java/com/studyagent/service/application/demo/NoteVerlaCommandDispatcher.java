package com.studyagent.service.application.demo;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.api.ApiCode;
import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.common.exception.BusinessException;
import com.studyagent.common.quota.FeatureCode;
import com.studyagent.common.verla.envelope.VerlaCommandEnvelope;
import com.studyagent.common.verla.envelope.VerlaConversationRef;
import com.studyagent.common.verla.envelope.VerlaProducerInfo;
import com.studyagent.common.verla.envelope.VerlaSessionRef;
import com.studyagent.common.verla.envelope.VerlaTurnRef;
import com.studyagent.common.verla.enums.VerlaCommandAction;
import com.studyagent.common.verla.enums.VerlaSessionKind;
import com.studyagent.common.verla.util.VerlaCorrelationId;
import com.studyagent.service.application.MqOutboxService;
import com.studyagent.service.application.demo.dto.NoteGenerateDispatchResult;
import com.studyagent.service.application.demo.dto.NoteTurnContext;
import com.studyagent.service.application.verla.VerlaConversationService;
import com.studyagent.service.application.verla.quota.NoteInfographicReservation;
import com.studyagent.service.application.verla.quota.VerlaQuotaContext;
import com.studyagent.service.application.verla.quota.VerlaQuotaService;
import com.studyagent.service.domain.demo.note.NoteConversation;
import com.studyagent.service.domain.demo.note.repo.DemoNoteRepository;
import com.studyagent.service.domain.demo.note.repo.DemoNoteRepository.Change;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.VerlaSession;
import com.studyagent.service.domain.verla.VerlaTurn;
import com.studyagent.service.domain.verla.repo.VerlaConversationRepository;
import com.studyagent.service.domain.verla.repo.VerlaSessionRepository;
import com.studyagent.service.domain.verla.repo.VerlaTurnRepository;
import com.studyagent.service.domain.verla.state.SessionEvent;
import com.studyagent.service.domain.verla.state.SessionStateMachine;
import com.studyagent.service.domain.verla.state.SessionStatus;
import com.studyagent.service.domain.verla.state.TurnStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.InetAddress;
import java.net.UnknownHostException;
import com.studyagent.common.analytics.AnalyticsEvents;
import com.studyagent.common.analytics.AnalyticsService;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 笔记生成的命令派发器：建立主线 turn / session 真行，并把 {@code cmd.note.generate}
 * 写入事务性 outbox。
 * <p>位于 agent-service 而非 agent-infra：{@link MqOutboxService#createVerlaCommand} 是
 * {@code REQUIRED} 传播，必须与 turn / session 落库处于同一事务，提交后才由
 * OutboxImmediateDispatcher 发送，避免 Python 先于 Java 事务可见地回投事件。
 * <p>会话 kind = NOTE，featureCode = demo_note_maker（纯免费记账）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NoteVerlaCommandDispatcher {

    private static final String PRODUCER_SERVICE = "java-agent-service";
    private static final String INSTANCE_ID = resolveHostname();
    private static final String DEFAULT_COMMAND_EXCHANGE = "studyagent.command";
    private static final int QUIZ_GRADE_NOTE_MAX_CHARS = 12_000;
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    @Value("${verla.mq.command-exchange:" + DEFAULT_COMMAND_EXCHANGE + "}")
    private String commandExchange;

    private final VerlaConversationRepository conversationRepository;
    private final VerlaTurnRepository turnRepository;
    private final VerlaSessionRepository sessionRepository;
    private final SessionStateMachine sessionStateMachine;
    private final VerlaConversationService conversationService;
    private final MqOutboxService mqOutboxService;
    private final VerlaQuotaService verlaQuotaService;
    private final DemoNoteRepository noteRepository;
    private final AnalyticsService analyticsService;

    private void captureAfterCommit(String userId, boolean examPrep, Map<String, Object> props) {
        Runnable capture = () -> analyticsService.capture(userId, examPrep
                ? AnalyticsEvents.EXAM_PREP_GENERATION_STARTED : AnalyticsEvents.NOTE_GENERATION_STARTED, props);
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            capture.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                capture.run();
            }
        });
    }

    /**
     * 派发一轮笔记回合。调用方须已把素材/消息落库
     * （{@code DemoNoteService.saveFirstTurn / prepareFollowUpTurn}）。
     *
     * @param noteConv    demo 会话（{@code verlaConversationId} 必填）
     * @param turnContext 本轮上下文：首轮标志、用户消息、编辑器基线、history、输出语言
     */
    @Transactional
    public NoteGenerateDispatchResult dispatch(NoteConversation noteConv, NoteTurnContext turnContext) {
        NoteTurnContext ctx = turnContext == null ? NoteTurnContext.builder().build() : turnContext;
        Long verlaConversationId = noteConv.getVerlaConversationId();
        if (verlaConversationId == null) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "会话尚未接入主线事件通道，请重新创建会话");
        }
        VerlaConversation verlaConv = conversationRepository.findById(verlaConversationId);
        if (verlaConv == null) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(),
                    "主线会话不存在: " + verlaConversationId);
        }
        String outputLanguage = ctx.getOutputLanguage();
        if (outputLanguage != null && !outputLanguage.isBlank()) {
            verlaConv = conversationService.setOutputLanguage(verlaConv, outputLanguage);
        }

        LocalDateTime now = DateTimeFormats.now();

        VerlaTurn turn = VerlaTurn.builder()
                .conversationId(verlaConversationId)
                .status(TurnStatus.CREATED.name())
                .completedSteps(0)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        turnRepository.save(turn);
        conversationRepository.touchOnNewTurn(verlaConversationId, turn.getId());

        // correlation_id 由三元组构成且带唯一约束，必须先 save 拿到自增 sessionId 再回填。
        VerlaSession session = VerlaSession.builder()
                .conversationId(verlaConversationId)
                .turnId(turn.getId())
                .kind(VerlaSessionKind.NOTE.name())
                .featureCode(FeatureCode.DEMO_NOTE_MAKER.getCode())
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(session);
        session.setCorrelationId(
                VerlaCorrelationId.of(verlaConversationId, turn.getId(), session.getId()));

        SessionStatus dispatching = sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH);
        session.setStatus(dispatching.name());
        session.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(session);

        // 商业化：笔记正文/导图/播客/测验不限次；只有知识图按张预占 1 次。
        // 余额不足不阻断笔记，只把图片状态置为 QUOTA_EXHAUSTED，由前端引导升级。
        // 用户在表单里取消勾选知识图时既不预占也不生成，避免白扣一次额度。
        boolean infographicRequested = ctx.getFeatures() == null
                || ctx.getFeatures().stream().anyMatch("infographic"::equalsIgnoreCase);
        if (ctx.isFirstTurn() && infographicRequested) {
            VerlaQuotaContext quotaCtx = VerlaQuotaContext.builder()
                    .clerkUserId(noteConv.getClerkUserId())
                    .conversationId(verlaConversationId)
                    .turnId(turn.getId())
                    .sessionId(session.getId())
                    .intent("NOTE_MAKER")
                    .build();
            NoteInfographicReservation reservation = isExamPrepConversation(noteConv)
                    ? verlaQuotaService.reserveForExamPrepInfographic(quotaCtx, false)
                    : verlaQuotaService.reserveForNoteInfographic(quotaCtx);
            noteConv.setInfographicStatus(reservation.allowed()
                    ? DemoNoteService.INFOGRAPHIC_STATUS_GENERATING
                    : DemoNoteService.INFOGRAPHIC_STATUS_QUOTA_EXHAUSTED);
            noteRepository.saveConversation(noteConv, Change.INFOGRAPHIC_STATUS);
        }

        VerlaCommandEnvelope envelope = VerlaCommandEnvelope.builder()
                .schemaVersion(1)
                .messageId("cmd-" + UUID.randomUUID())
                .correlationId(session.getCorrelationId())
                .orderingKey(VerlaCorrelationId.orderingKey(session.getId()))
                .action(VerlaCommandAction.CMD_NOTE_GENERATE.getCode())
                .timestamp(Instant.now())
                .producer(VerlaProducerInfo.builder()
                        .service(PRODUCER_SERVICE)
                        .instanceId(INSTANCE_ID)
                        .build())
                .conversation(VerlaConversationRef.builder()
                        .conversationId(verlaConversationId)
                        .userId(verlaConv.getUserId())
                        .build())
                .turn(VerlaTurnRef.builder()
                        .turnId(turn.getId())
                        .build())
                .session(VerlaSessionRef.builder()
                        .sessionId(session.getId())
                        .kind(VerlaSessionKind.NOTE)
                        .feature(session.getFeatureCode())
                        .build())
                .payload(buildPayload(noteConv, verlaConv, ctx))
                .build();

        mqOutboxService.createVerlaCommand(
                envelope, commandExchange, VerlaCommandAction.CMD_NOTE_GENERATE.getCode());

        boolean isExamPrep = isExamPrepConversation(noteConv);
        Map<String, Object> analyticsProps = new HashMap<>();
        analyticsProps.put("task_type", isExamPrep ? "exam_prep" : "note");
        analyticsProps.put("conversation_id", verlaConversationId);
        analyticsProps.put("note_conversation_id", noteConv.getId());
        analyticsProps.put("turn_id", turn.getId());
        analyticsProps.put("session_id", session.getId());
        if (noteConv.getSourceType() != null) {
            analyticsProps.put("source_type", noteConv.getSourceType());
        }
        analyticsProps.put("first_turn", ctx.isFirstTurn());
        analyticsProps.put("has_file", noteConv.getAttachmentObjectId() != null);
        if (ctx.getOutputLanguage() != null) {
            analyticsProps.put("output_language", ctx.getOutputLanguage());
        }
        captureAfterCommit(noteConv.getClerkUserId(), isExamPrep, analyticsProps);

        log.info("[Notes] dispatched cmd.note.generate noteConvId={}, verlaConvId={}, turnId={}, sessionId={}, "
                        + "firstTurn={}, historyMessages={}",
                noteConv.getId(), verlaConversationId, turn.getId(), session.getId(),
                ctx.isFirstTurn(), ctx.getHistory() == null ? 0 : ctx.getHistory().size());

        return NoteGenerateDispatchResult.builder()
                .verlaConversationId(verlaConversationId)
                .turnId(turn.getId())
                .sessionId(session.getId())
                .correlationId(session.getCorrelationId())
                .build();
    }

    /**
     * 知识图单图重试：只重跑图片，不重写笔记、不追加聊天消息。
     * <p>复用 {@code cmd.note.generate} 动作以避免新增 MQ 路由；payload.mode 让 Python
     * 直接进入 infographic_only 分支。额度预占失败时抛 InsufficientQuotaException，
     * 前端据此打开会员升级弹窗。
     */
    @Transactional
    public NoteGenerateDispatchResult dispatchInfographicRetry(NoteConversation noteConv, String requestId) {
        return dispatchInfographicRetry(noteConv, requestId, null, null);
    }

    @Transactional
    public NoteGenerateDispatchResult dispatchInfographicRetry(NoteConversation noteConv,
                                                               String requestId,
                                                               String infographicStyle,
                                                               String query) {
        if (noteConv == null) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "会话不存在");
        }
        // 两个知识图入口都经过这里。不能用控制器在事务外读取的状态判断是否可重试。
        noteConv = noteRepository.getOwnedConversation(noteConv.getClerkUserId(), noteConv.getId())
                .orElseThrow(() -> new BusinessException(ApiCode.PARAM_ERROR.getCode(), "会话不存在"));
        if (noteConv.getNoteMd() == null || noteConv.getNoteMd().isBlank()) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "笔记正文为空，无法生成知识图");
        }
        String currentStatus = noteConv.getInfographicStatus();
        if (DemoNoteService.INFOGRAPHIC_STATUS_GENERATING.equals(currentStatus)) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "知识图正在生成，请稍候");
        }
        if (DemoNoteService.INFOGRAPHIC_STATUS_READY.equals(currentStatus)) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "知识图已生成");
        }

        Long verlaConversationId = noteConv.getVerlaConversationId();
        if (verlaConversationId == null) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "会话尚未接入主线事件通道");
        }
        VerlaConversation verlaConv = conversationRepository.findById(verlaConversationId);
        if (verlaConv == null) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(),
                    "主线会话不存在: " + verlaConversationId);
        }

        LocalDateTime now = DateTimeFormats.now();
        VerlaTurn turn = VerlaTurn.builder()
                .conversationId(verlaConversationId)
                .status(TurnStatus.CREATED.name())
                .completedSteps(0)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        turnRepository.save(turn);
        conversationRepository.touchOnNewTurn(verlaConversationId, turn.getId());

        VerlaSession session = VerlaSession.builder()
                .conversationId(verlaConversationId)
                .turnId(turn.getId())
                .kind(VerlaSessionKind.NOTE.name())
                .featureCode(FeatureCode.DEMO_NOTE_MAKER.getCode())
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(session);
        session.setCorrelationId(
                VerlaCorrelationId.of(verlaConversationId, turn.getId(), session.getId()));
        SessionStatus dispatching = sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH);
        session.setStatus(dispatching.name());
        session.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(session);

        String retryId = requestId == null || requestId.isBlank()
                ? UUID.randomUUID().toString() : requestId.trim();
        VerlaQuotaContext retryQuotaCtx = VerlaQuotaContext.builder()
                .clerkUserId(noteConv.getClerkUserId())
                .conversationId(verlaConversationId)
                .turnId(turn.getId())
                .sessionId(session.getId())
                .intent("NOTE_MAKER_INFOGRAPHIC_RETRY")
                .requestId(retryId)
                .build();
        if (isExamPrepConversation(noteConv)) {
            verlaQuotaService.reserveForExamPrepInfographic(retryQuotaCtx, true);
        } else {
            verlaQuotaService.reserveForNoteInfographic(retryQuotaCtx, true);
        }

        noteConv.setInfographicStatus(DemoNoteService.INFOGRAPHIC_STATUS_GENERATING);
        noteConv.setInfographicUrl(null);
        noteConv.setUpdatedAt(LocalDateTime.now());
        noteRepository.saveConversation(noteConv, Change.INFOGRAPHIC);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mode", "infographic_only");
        if (noteConv.getFeatures() != null && noteConv.getFeatures().contains("exam_prep")) {
            payload.put("isExamPrep", true);
        }
        payload.put("noteMd", noteConv.getNoteMd());
        payload.put("title", noteConv.getTitle());
        payload.put("outputLanguage", conversationService.resolveOutputLanguage(verlaConv));
        String resolvedStyle = (infographicStyle != null && !infographicStyle.isBlank())
                ? infographicStyle.trim()
                : (noteConv.getInfographicStyle() == null || noteConv.getInfographicStyle().isBlank()
                        ? DemoNoteService.INFOGRAPHIC_STYLE_CLASSIC : noteConv.getInfographicStyle());
        payload.put("infographicStyle", resolvedStyle);
        if (query != null && !query.isBlank()) {
            payload.put("query", query.trim());
        }
        payload.put("noteConversationId", noteConv.getId());
        payload.put("requestId", retryId);
        Map<String, Object> examRefs = parseExamReferences(noteConv.getExamReferencesJson());
        if (examRefs != null && !examRefs.isEmpty()) {
            payload.put("examReferences", examRefs);
        }

        VerlaCommandEnvelope envelope = VerlaCommandEnvelope.builder()
                .schemaVersion(1)
                .messageId("cmd-" + UUID.randomUUID())
                .correlationId(session.getCorrelationId())
                .orderingKey(VerlaCorrelationId.orderingKey(session.getId()))
                .action(VerlaCommandAction.CMD_NOTE_GENERATE.getCode())
                .timestamp(Instant.now())
                .producer(VerlaProducerInfo.builder()
                        .service(PRODUCER_SERVICE)
                        .instanceId(INSTANCE_ID)
                        .build())
                .conversation(VerlaConversationRef.builder()
                        .conversationId(verlaConversationId)
                        .userId(verlaConv.getUserId())
                        .build())
                .turn(VerlaTurnRef.builder()
                        .turnId(turn.getId())
                        .build())
                .session(VerlaSessionRef.builder()
                        .sessionId(session.getId())
                        .kind(VerlaSessionKind.NOTE)
                        .feature(session.getFeatureCode())
                        .build())
                .payload(payload)
                .build();

        mqOutboxService.createVerlaCommand(
                envelope, commandExchange, VerlaCommandAction.CMD_NOTE_GENERATE.getCode());

        boolean isExamPrep = isExamPrepConversation(noteConv);
        Map<String, Object> analyticsProps = new HashMap<>();
        analyticsProps.put("task_type", isExamPrep ? "exam_prep" : "note");
        analyticsProps.put("conversation_id", verlaConversationId);
        analyticsProps.put("note_conversation_id", noteConv.getId());
        analyticsProps.put("turn_id", turn.getId());
        analyticsProps.put("session_id", session.getId());
        analyticsProps.put("mode", "infographic_only");
        captureAfterCommit(noteConv.getClerkUserId(), isExamPrep, analyticsProps);

        log.info("[Notes] dispatched infographic retry noteConvId={}, verlaConvId={}, turnId={}, sessionId={}, requestId={}",
                noteConv.getId(), verlaConversationId, turn.getId(), session.getId(), retryId);

        return NoteGenerateDispatchResult.builder()
                .verlaConversationId(verlaConversationId)
                .turnId(turn.getId())
                .sessionId(session.getId())
                .correlationId(session.getCorrelationId())
                .build();
    }

    /**
     * 按功能补生成：只生成 mindmap / podcast / quiz 中的一项；infographic 委托单图重试。
     * <p>不重写笔记、不追加聊天消息，适合用户在 tab 内点击「生成」。
     */
    @Transactional
    public NoteGenerateDispatchResult dispatchExtraGeneration(NoteConversation noteConv,
                                                              String rawFeature,
                                                              String requestId) {
        return dispatchExtraGeneration(noteConv, rawFeature, requestId, null, false);
    }

    /**
     * 按功能补生成（或按定制选项重新生成播客）：只生成 mindmap / podcast / quiz 中的一项；
     * infographic 委托单图重试。
     */
    @Transactional
    public NoteGenerateDispatchResult dispatchExtraGeneration(NoteConversation noteConv,
                                                              String rawFeature,
                                                              String requestId,
                                                              Map<String, Object> podcastOptions,
                                                              boolean force) {
        return dispatchExtraGeneration(noteConv, rawFeature, requestId, podcastOptions, null, null, null, force);
    }

    @Transactional
    public NoteGenerateDispatchResult dispatchExtraGeneration(NoteConversation noteConv,
                                                              String rawFeature,
                                                              String requestId,
                                                              Map<String, Object> podcastOptions,
                                                              Map<String, Object> quizOptions,
                                                              String infographicStyle,
                                                              String query,
                                                              boolean force) {
        if (noteConv == null) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "会话不存在");
        }
        String feature = rawFeature == null ? "" : rawFeature.trim().toLowerCase(java.util.Locale.ROOT);
        if ("infographic".equals(feature)) {
            return dispatchInfographicRetry(noteConv, requestId, infographicStyle, query);
        }
        if (!List.of("mindmap", "podcast", "quiz").contains(feature)) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(),
                    "feature 只支持 mindmap、podcast、quiz 或 infographic");
        }
        if (noteConv.getNoteMd() == null || noteConv.getNoteMd().isBlank()) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "笔记正文为空，无法生成扩展内容");
        }
        boolean allowRegenerate = force && "podcast".equals(feature);
        boolean alreadyGenerated = switch (feature) {
            case "mindmap" -> noteConv.getMindmapJson() != null && !noteConv.getMindmapJson().isBlank();
            case "podcast" -> !allowRegenerate && noteConv.getBlogMd() != null && !noteConv.getBlogMd().isBlank();
            case "quiz" -> noteConv.getQuizJson() != null && !noteConv.getQuizJson().isBlank();
            default -> false;
        };
        if (alreadyGenerated) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "该功能已经生成");
        }

        Map<String, Object> extraFields = new LinkedHashMap<>();
        if ("podcast".equals(feature) && podcastOptions != null && !podcastOptions.isEmpty()) {
            extraFields.put("podcastOptions", podcastOptions);
        }
        if ("quiz".equals(feature) && quizOptions != null && !quizOptions.isEmpty()) {
            extraFields.put("quizOptions", quizOptions);
        }
        if (query != null && !query.isBlank()) {
            extraFields.put("query", query.trim());
        }
        return dispatchExtrasPayload(noteConv, feature, requestId, extraFields);
    }

    /**
     * 基于现有笔记与错题/追问追加新模拟题：复用 {@code cmd.note.generate} + {@code mode=extras_only} + {@code feature=quiz}，
     * 通过 {@code appendQuiz=true} 让 Python 生成不重复的新题并由 Java 追加到 {@code quizJson.questions} 末尾。
     */
    @Transactional
    public NoteGenerateDispatchResult dispatchQuizAppend(NoteConversation noteConv,
                                                         Map<String, Object> quizOptions,
                                                         String query,
                                                         List<Map<String, Object>> wrongQuestions,
                                                         String requestId) {
        if (noteConv == null) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "会话不存在");
        }
        if (noteConv.getNoteMd() == null || noteConv.getNoteMd().isBlank()) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "笔记正文为空，无法继续出题");
        }
        Map<String, Object> extraFields = new LinkedHashMap<>();
        extraFields.put("appendQuiz", true);
        if (quizOptions != null && !quizOptions.isEmpty()) {
            extraFields.put("quizOptions", quizOptions);
        }
        if (query != null && !query.isBlank()) {
            extraFields.put("query", query.trim());
        }
        if (wrongQuestions != null && !wrongQuestions.isEmpty()) {
            extraFields.put("wrongQuestions", wrongQuestions);
        }
        List<String> existingQuestions = extractExistingQuestionPrompts(noteConv.getQuizJson());
        if (existingQuestions.size() >= DemoNoteService.MAX_QUIZ_QUESTIONS) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(),
                    "模拟题已达上限（最多 " + DemoNoteService.MAX_QUIZ_QUESTIONS + " 题）");
        }
        if (!existingQuestions.isEmpty()) {
            extraFields.put("existingQuestions", existingQuestions);
        }
        return dispatchExtrasPayload(noteConv, "quiz", requestId, extraFields);
    }

    private List<String> extractExistingQuestionPrompts(String rawQuizJson) {
        if (rawQuizJson == null || rawQuizJson.isBlank()) {
            return List.of();
        }
        try {
            Object parsed = JSON_MAPPER.readValue(rawQuizJson, Object.class);
            List<?> rawList = null;
            if (parsed instanceof List<?> list) {
                rawList = list;
            } else if (parsed instanceof Map<?, ?> map && map.get("questions") instanceof List<?> list) {
                rawList = list;
            }
            if (rawList == null) {
                return List.of();
            }
            List<String> prompts = new java.util.ArrayList<>();
            for (Object item : rawList) {
                if (item instanceof Map<?, ?> qMap && qMap.get("question") != null) {
                    String text = String.valueOf(qMap.get("question")).trim();
                    if (!text.isEmpty()) {
                        prompts.add(text);
                    }
                }
                if (prompts.size() >= 30) {
                    break;
                }
            }
            return prompts;
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private NoteGenerateDispatchResult dispatchExtrasPayload(NoteConversation noteConv,
                                                             String feature,
                                                             String requestId,
                                                             Map<String, Object> extraFields) {
        Long verlaConversationId = noteConv.getVerlaConversationId();
        if (verlaConversationId == null) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "会话尚未接入主线事件通道");
        }
        VerlaConversation verlaConv = conversationRepository.findById(verlaConversationId);
        if (verlaConv == null) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(),
                    "主线会话不存在: " + verlaConversationId);
        }

        LocalDateTime now = DateTimeFormats.now();
        VerlaTurn turn = VerlaTurn.builder()
                .conversationId(verlaConversationId)
                .status(TurnStatus.CREATED.name())
                .completedSteps(0)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        turnRepository.save(turn);
        conversationRepository.touchOnNewTurn(verlaConversationId, turn.getId());

        VerlaSession session = VerlaSession.builder()
                .conversationId(verlaConversationId)
                .turnId(turn.getId())
                .kind(VerlaSessionKind.NOTE.name())
                .featureCode(FeatureCode.DEMO_NOTE_MAKER.getCode())
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(session);
        session.setCorrelationId(
                VerlaCorrelationId.of(verlaConversationId, turn.getId(), session.getId()));
        SessionStatus dispatching = sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH);
        session.setStatus(dispatching.name());
        session.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(session);

        String retryId = requestId == null || requestId.isBlank()
                ? UUID.randomUUID().toString() : requestId.trim();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mode", "extras_only");
        if (noteConv.getFeatures() != null && noteConv.getFeatures().contains("exam_prep")) {
            payload.put("isExamPrep", true);
        }
        payload.put("feature", feature);
        payload.put("noteMd", noteConv.getNoteMd());
        payload.put("title", noteConv.getTitle());
        payload.put("outputLanguage", conversationService.resolveOutputLanguage(verlaConv));
        payload.put("noteConversationId", noteConv.getId());
        payload.put("requestId", retryId);
        Map<String, Object> examRefs = parseExamReferences(noteConv.getExamReferencesJson());
        if (examRefs != null && !examRefs.isEmpty()) {
            payload.put("examReferences", examRefs);
        }
        if (extraFields != null && !extraFields.isEmpty()) {
            payload.putAll(extraFields);
        }

        VerlaCommandEnvelope envelope = VerlaCommandEnvelope.builder()
                .schemaVersion(1)
                .messageId("cmd-" + UUID.randomUUID())
                .correlationId(session.getCorrelationId())
                .orderingKey(VerlaCorrelationId.orderingKey(session.getId()))
                .action(VerlaCommandAction.CMD_NOTE_GENERATE.getCode())
                .timestamp(Instant.now())
                .producer(VerlaProducerInfo.builder()
                        .service(PRODUCER_SERVICE)
                        .instanceId(INSTANCE_ID)
                        .build())
                .conversation(VerlaConversationRef.builder()
                        .conversationId(verlaConversationId)
                        .userId(verlaConv.getUserId())
                        .build())
                .turn(VerlaTurnRef.builder()
                        .turnId(turn.getId())
                        .build())
                .session(VerlaSessionRef.builder()
                        .sessionId(session.getId())
                        .kind(VerlaSessionKind.NOTE)
                        .feature(session.getFeatureCode())
                        .build())
                .payload(payload)
                .build();

        mqOutboxService.createVerlaCommand(
                envelope, commandExchange, VerlaCommandAction.CMD_NOTE_GENERATE.getCode());

        log.info("[Notes] dispatched extras generation noteConvId={}, verlaConvId={}, turnId={}, sessionId={}, feature={}, requestId={}",
                noteConv.getId(), verlaConversationId, turn.getId(), session.getId(), feature, retryId);

        return NoteGenerateDispatchResult.builder()
                .verlaConversationId(verlaConversationId)
                .turnId(turn.getId())
                .sessionId(session.getId())
                .correlationId(session.getCorrelationId())
                .build();
    }

    /**
     * 模拟试卷简答题异步批改：统一走 {@code cmd.note.generate} + {@code mode=quiz_grade}，
     * 不触碰知识图额度，也不追加聊天消息。
     */
    @Transactional
    public NoteGenerateDispatchResult dispatchQuizGrading(NoteConversation noteConv, String attemptId) {
        if (noteConv == null) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "会话不存在");
        }
        if (noteConv.getQuizJson() == null || noteConv.getQuizJson().isBlank()) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "模拟试卷尚未生成，无法批改");
        }
        if (noteConv.getQuizAttemptJson() == null || noteConv.getQuizAttemptJson().isBlank()) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "答卷记录不存在");
        }
        Long verlaConversationId = noteConv.getVerlaConversationId();
        if (verlaConversationId == null) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "会话尚未接入主线事件通道");
        }
        VerlaConversation verlaConv = conversationRepository.findById(verlaConversationId);
        if (verlaConv == null) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(),
                    "主线会话不存在: " + verlaConversationId);
        }

        LocalDateTime now = DateTimeFormats.now();
        VerlaTurn turn = VerlaTurn.builder()
                .conversationId(verlaConversationId)
                .status(TurnStatus.CREATED.name())
                .completedSteps(0)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        turnRepository.save(turn);
        conversationRepository.touchOnNewTurn(verlaConversationId, turn.getId());

        VerlaSession session = VerlaSession.builder()
                .conversationId(verlaConversationId)
                .turnId(turn.getId())
                .kind(VerlaSessionKind.NOTE.name())
                .featureCode(FeatureCode.DEMO_NOTE_MAKER.getCode())
                .status(SessionStatus.CREATED.name())
                .correlationId("placeholder")
                .expectedSeq(1L)
                .lastEventSeq(0L)
                .startedAt(now)
                .lastProgressAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        sessionRepository.save(session);
        session.setCorrelationId(
                VerlaCorrelationId.of(verlaConversationId, turn.getId(), session.getId()));
        SessionStatus dispatching = sessionStateMachine.next(SessionStatus.CREATED, SessionEvent.DISPATCH);
        session.setStatus(dispatching.name());
        session.setUpdatedAt(LocalDateTime.now());
        sessionRepository.save(session);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("mode", "quiz_grade");
        if (noteConv.getFeatures() != null && noteConv.getFeatures().contains("exam_prep")) {
            payload.put("isExamPrep", true);
        }
        payload.put("noteConversationId", noteConv.getId());
        payload.put("attemptId", attemptId);
        payload.put("quizJson", noteConv.getQuizJson());
        payload.put("quizAttemptJson", noteConv.getQuizAttemptJson());
        String noteMd = noteConv.getNoteMd() == null ? "" : noteConv.getNoteMd();
        payload.put("noteMd", noteMd.length() > QUIZ_GRADE_NOTE_MAX_CHARS
                ? noteMd.substring(0, QUIZ_GRADE_NOTE_MAX_CHARS) : noteMd);
        payload.put("outputLanguage", conversationService.resolveOutputLanguage(verlaConv));
        Map<String, Object> examRefs = parseExamReferences(noteConv.getExamReferencesJson());
        if (examRefs != null && !examRefs.isEmpty()) {
            payload.put("examReferences", examRefs);
        }

        VerlaCommandEnvelope envelope = VerlaCommandEnvelope.builder()
                .schemaVersion(1)
                .messageId("cmd-" + UUID.randomUUID())
                .correlationId(session.getCorrelationId())
                .orderingKey(VerlaCorrelationId.orderingKey(session.getId()))
                .action(VerlaCommandAction.CMD_NOTE_GENERATE.getCode())
                .timestamp(Instant.now())
                .producer(VerlaProducerInfo.builder()
                        .service(PRODUCER_SERVICE)
                        .instanceId(INSTANCE_ID)
                        .build())
                .conversation(VerlaConversationRef.builder()
                        .conversationId(verlaConversationId)
                        .userId(verlaConv.getUserId())
                        .build())
                .turn(VerlaTurnRef.builder()
                        .turnId(turn.getId())
                        .build())
                .session(VerlaSessionRef.builder()
                        .sessionId(session.getId())
                        .kind(VerlaSessionKind.NOTE)
                        .feature(session.getFeatureCode())
                        .build())
                .payload(payload)
                .build();

        mqOutboxService.createVerlaCommand(
                envelope, commandExchange, VerlaCommandAction.CMD_NOTE_GENERATE.getCode());

        log.info("[Notes] dispatched quiz grading noteConvId={}, verlaConvId={}, turnId={}, sessionId={}, attemptId={}",
                noteConv.getId(), verlaConversationId, turn.getId(), session.getId(), attemptId);

        return NoteGenerateDispatchResult.builder()
                .verlaConversationId(verlaConversationId)
                .turnId(turn.getId())
                .sessionId(session.getId())
                .correlationId(session.getCorrelationId())
                .build();
    }

    /**
     * payload 字段是 Java / Python 的隐式契约，Python 侧 {@code NoteService} 直接按 key 取值：
     * <ul>
     *   <li>{@code message} —— 本轮用户说了什么（首轮 = 表单 query，可空；后续轮必填）</li>
     *   <li>{@code documentContentMd} —— 编辑器当前基线（后续轮前端 flushSave 后带上）</li>
     *   <li>{@code documentBaseVersion} —— 编辑器持有的版本号（乐观锁基线，首轮为 0）</li>
     *   <li>{@code history} —— 最近若干轮 {@code {role,content}}（已按条数 + 字节双预算裁剪）</li>
     *   <li>{@code outputLanguage} —— 取自 workspace_json，缺省 english</li>
     *   <li>{@code courseName} / {@code learningGoal} —— 从会话行取（首轮由表单落库），每轮都下发</li>
     *   <li>{@code noteConversationId} —— demo 主键，仅排障用（事件回填按主线 id 反查）</li>
     *   <li><b>仅首轮</b>：{@code sourceType} / {@code objectId} / {@code inputText} / {@code filename}</li>
     * </ul>
     * <p><b>素材字段只在首轮下发</b>：Python 以「payload 是否带 objectId/inputText」判定首轮，
     * 若后续轮也带上，会重复解析素材并把这一轮当成首轮重写整篇笔记。
     */
    private Map<String, Object> buildPayload(NoteConversation noteConv, VerlaConversation verlaConv,
                                             NoteTurnContext ctx) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("message", blankToNull(ctx.getMessage()));
        payload.put("documentContentMd", ctx.getDocumentContentMd() == null ? "" : ctx.getDocumentContentMd());
        payload.put("documentBaseVersion",
                ctx.getDocumentBaseVersion() == null ? 0L : ctx.getDocumentBaseVersion());
        payload.put("history", ctx.getHistory() == null ? List.of() : ctx.getHistory());
        // 用户显式引用的历史笔记（已做归属校验与双预算裁剪）；空列表也要下发，
        // 让 Python 侧「有没有引用」始终是一个确定的值。
        payload.put("referencedNotes",
                ctx.getReferencedNotes() == null ? List.of() : ctx.getReferencedNotes());
        payload.put("referencedViews",
                ctx.getReferencedViews() == null ? List.of() : ctx.getReferencedViews());
        // 联网开关：true 时 Python 才挂 search_wiki / search_serper
        payload.put("webSearch", ctx.isWebSearch());
        payload.put("outputLanguage", conversationService.resolveOutputLanguage(verlaConv));
        // 课程名/学习目标是会话级设置：首轮落库后每轮都从会话行下发，后续轮不必再传表单
        payload.put("courseName", noteConv.getCourseName());
        payload.put("learningGoal", noteConv.getLearningGoal());
        payload.put("infographicStyle",
                noteConv.getInfographicStyle() == null || noteConv.getInfographicStyle().isBlank()
                        ? DemoNoteService.INFOGRAPHIC_STYLE_CLASSIC : noteConv.getInfographicStyle());
        // 首轮才生成知识图；额度不足或用户未勾选时 Python 只跳过图片，其他 extras 照常。
        boolean infographicRequested = ctx.getFeatures() == null
                || ctx.getFeatures().stream().anyMatch("infographic"::equalsIgnoreCase);
        payload.put("infographicEnabled", ctx.isFirstTurn()
                && infographicRequested
                && !DemoNoteService.INFOGRAPHIC_STATUS_QUOTA_EXHAUSTED.equals(noteConv.getInfographicStatus()));
        payload.put("noteConversationId", noteConv.getId());
        // Exam Prep 的会话行用 features=exam_prep 标记；每一轮都要下发 mode，
        // 否则后续轮会被 Python 当作普通 AI Note 回合处理。
        boolean isExamPrep = isExamPrepConversation(noteConv);
        if (isExamPrep) {
            payload.put("mode", "exam_prep");
            payload.put("isExamPrep", true);
        }
        Map<String, Object> examRefs = ctx.getExamReferences() != null && !ctx.getExamReferences().isEmpty()
                ? ctx.getExamReferences()
                : parseExamReferences(noteConv.getExamReferencesJson());
        if (examRefs != null && !examRefs.isEmpty()) {
            payload.put("examReferences", examRefs);
        }
        if (ctx.isFirstTurn()) {
            // null 表示旧客户端未选择，Python 沿用「全部生成」；空列表表示只生成笔记正文。
            if (ctx.getFeatures() != null) {
                payload.put("features", ctx.getFeatures());
            }
            if (ctx.getPodcastOptions() != null && !ctx.getPodcastOptions().isEmpty()) {
                payload.put("podcastOptions", ctx.getPodcastOptions());
            }
            if (ctx.getQuizOptions() != null && !ctx.getQuizOptions().isEmpty()) {
                payload.put("quizOptions", ctx.getQuizOptions());
            }
            payload.put("sourceType", noteConv.getSourceType());
            payload.put("objectId", noteConv.getAttachmentObjectId());
            payload.put("inputText", noteConv.getInputText());
            if (noteConv.getYoutubeUrl() != null && !noteConv.getYoutubeUrl().isBlank()) {
                payload.put("youtubeUrl", noteConv.getYoutubeUrl());
            }
            // 文件或 file_youtube 来源都要下发真实文件名；文本来源 title 是正文片段，不能当来源名。
            boolean hasFileSource = DemoNoteService.SOURCE_TYPE_FILE.equals(noteConv.getSourceType())
                    || DemoNoteService.SOURCE_TYPE_FILE_YOUTUBE.equals(noteConv.getSourceType());
            String resolvedFilename = noteConv.getAttachmentFilename() != null && !noteConv.getAttachmentFilename().isBlank()
                    ? noteConv.getAttachmentFilename() : noteConv.getTitle();
            payload.put("filename", hasFileSource ? resolvedFilename : null);
        }
        return payload;
    }

    private static Map<String, Object> parseExamReferences(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }
        try {
            return JSON_MAPPER.readValue(rawJson, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("[Notes] failed to parse examReferencesJson: {}", e.getMessage());
            return null;
        }
    }

    private static boolean isExamPrepConversation(NoteConversation noteConv) {
        return noteConv != null
                && noteConv.getFeatures() != null
                && noteConv.getFeatures().toLowerCase(java.util.Locale.ROOT).contains("exam_prep");
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String resolveHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown-host";
        }
    }
}
