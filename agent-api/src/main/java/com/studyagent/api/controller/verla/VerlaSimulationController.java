package com.studyagent.api.controller.verla;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.api.common.Result;
import com.studyagent.api.dto.verla.response.VerlaConversationVO;
import com.studyagent.api.web.verla.VerlaPublicId;
import com.studyagent.common.api.ApiCode;
import com.studyagent.common.exception.BusinessException;
import com.studyagent.common.verla.id.VerlaPublicIdType;
import com.studyagent.infra.service.simulation.SimulationPassService;
import com.studyagent.service.application.verla.VerlaConversationService;
import com.studyagent.service.application.verla.VerlaTurnOrchestrator;
import com.studyagent.service.application.verla.entitlement.EntitlementService;
import com.studyagent.service.application.verla.dto.SendMessageCommand;
import com.studyagent.service.application.verla.dto.SendMessageResult;
import com.studyagent.infra.service.simulation.SimulationEntitlementService;
import com.studyagent.service.domain.file.OssStorageService;
import com.studyagent.service.domain.verla.VerlaArtifact;
import com.studyagent.service.domain.verla.VerlaAttachment;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.VerlaMessage;
import com.studyagent.service.domain.verla.VerlaSession;
import com.studyagent.service.domain.verla.VerlaTurn;
import com.studyagent.service.domain.verla.repo.VerlaArtifactRepository;
import com.studyagent.service.domain.verla.repo.VerlaMessageRepository;
import com.studyagent.service.domain.verla.repo.VerlaAttachmentRepository;
import com.studyagent.service.domain.verla.repo.VerlaSessionRepository;
import com.studyagent.service.domain.verla.repo.VerlaTurnRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Simulation Lab：单轮创建、状态与产物读取。
 *
 * 这里不复用 Assignment 的 plan/clarify/chat 入口；generate 复用既有
 * turn/session/outbox/SSE 基础设施，但会话 kind 固定为 SIMULATION，已生成的
 * conversation 不允许再次发送消息。
 */
@Slf4j
@RestController
@RequestMapping("/v1/verla/simulations")
@RequiredArgsConstructor
public class VerlaSimulationController {

    private static final String KIND_SIMULATION_HTML = "simulation_html";
    private static final String INTENT_SIMULATION = "SIMULATION";
    private static final int MAX_PROMPT_CHARS = 6000;
    private static final long MAX_FILE_BYTES = 32L * 1024 * 1024;
    private static final int MAX_ATTACHMENTS_JSON_CHARS = 32 * 1024;
    /** Per-user concurrent generations; matches the worker's simulation generate pool. */
    @org.springframework.beans.factory.annotation.Value("${verla.simulation.max-active-runs:4}")
    private int maxActiveRuns = 4;
    private static final int MAX_DAILY_RUNS = 50;
    private static final Pattern HEAD_TAG = Pattern.compile("<head\\b[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final String HIDDEN_GUARD =
            "<style data-verla-hidden-guard>[hidden]{display:none!important}</style>";

    private final VerlaConversationService conversationService;
    private final VerlaTurnOrchestrator turnOrchestrator;
    private final VerlaTurnRepository turnRepository;
    private final VerlaSessionRepository sessionRepository;
    private final VerlaArtifactRepository artifactRepository;
    private final VerlaMessageRepository messageRepository;
    private final VerlaAttachmentRepository attachmentRepository;
    private final OssStorageService ossStorageService;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;
    private final SimulationPassService simulationPassService;
    private final SimulationEntitlementService simulationEntitlementService;
    private final EntitlementService planEntitlementService;

    @org.springframework.beans.factory.annotation.Value("${app.public-site-url:https://verla.io}")
    private String frontendUrl;

    @GetMapping("/config")
    public Result<Map<String, Object>> config(
            @RequestAttribute("clerkUserId") String clerkUserId) {
        ensureLogin(clerkUserId);
        SimulationEntitlementService.Entitlement entitlement =
                simulationEntitlementService.resolve(clerkUserId);
        SimulationPassService.Access access =
                simulationPassService.access(clerkUserId, entitlement.membershipIncluded());
        Map<String, Object> pass = new LinkedHashMap<>();
        pass.put("active", access.active());
        pass.put("admin", access.admin());
        pass.put("purchasable", access.purchasable()
                && !SimulationEntitlementService.ENTITLEMENT_PAYMENT_RECOVERY.equals(entitlement.entitlement()));
        pass.put("membershipIncluded", access.membershipIncluded());
        pass.put("freeTrialAvailable", entitlement.freeTrialAvailable());
        pass.put("freeTrialUsed", entitlement.freeTrialUsed());
        pass.put("passCode", access.passCode());
        pass.put("expiresAt", access.expiresAt() == null ? null : access.expiresAt().toString());
        pass.put("amountCents", access.amountCents());
        pass.put("currency", access.currency());
        pass.put("accessDays", access.accessDays());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("createEnabled", entitlement.canCreate());
        body.put("canCreate", entitlement.canCreate());
        body.put("previewLocked", entitlement.previewLocked());
        body.put("entitlement", entitlement.entitlement());
        body.put("unlimited", entitlement.unlimited());
        body.put("limit", entitlement.limit());
        body.put("used", entitlement.used());
        body.put("remaining", entitlement.remaining());
        body.put("periodStart", entitlement.periodStart() == null ? null : entitlement.periodStart().toString());
        body.put("periodEnd", entitlement.periodEnd() == null ? null : entitlement.periodEnd().toString());
        body.put("attachmentsEnabled", true);
        body.put("maxFiles", planEntitlementService.getEffectiveEntitlements(clerkUserId).maxFiles());
        body.put("maxFileBytes", MAX_FILE_BYTES);
        body.put("maxExtractedChars", 30000);
        body.put("maxActiveRuns", effectiveMaxActiveRuns(entitlement));
        body.put("maxDailyRuns", MAX_DAILY_RUNS);
        body.put("pass", pass);
        return Result.success(body);
    }

    @PostMapping("/pass/checkout")
    public Result<Map<String, Object>> passCheckout(
            @RequestAttribute("clerkUserId") String clerkUserId) {
        ensureLogin(clerkUserId);
        SimulationEntitlementService.Entitlement entitlement =
                simulationEntitlementService.resolve(clerkUserId);
        if (SimulationEntitlementService.ENTITLEMENT_PAYMENT_RECOVERY.equals(entitlement.entitlement())) {
            throw paymentRecoveryRequired("simulation_pass_purchase");
        }
        if (entitlement.membershipIncluded()) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(),
                    "simulation lab is included in your membership");
        }
        // Buying while a pass is active extends it from the current expiry.
        try {
            return Result.success(Map.of("url", simulationPassService.createCheckout(clerkUserId)));
        } catch (com.studyagent.service.domain.billing.BillingDomainException e) {
            if ("PAYMENT_PROCESSING".equals(e.getCode())) return Result.error(ApiCode.PAYMENT_PROCESSING);
            throw e;
        }
    }

    private void requireCanCreate(String clerkUserId) {
        SimulationEntitlementService.Entitlement entitlement =
                simulationEntitlementService.resolve(clerkUserId);
        if (SimulationEntitlementService.ENTITLEMENT_PAYMENT_RECOVERY.equals(entitlement.entitlement())) {
            throw paymentRecoveryRequired("simulation_create");
        }
        if (!entitlement.canCreate()) {
            throw new BusinessException(ApiCode.SIMULATION_PASS_REQUIRED.getCode(),
                    "simulation lab pass required");
        }
    }

    private BusinessException paymentRecoveryRequired(String blockedAction) {
        return BusinessException.withData(ApiCode.PAYMENT_RECOVERY_REQUIRED,
                com.studyagent.common.exception.CommercialBlockData.builder()
                        .reasonCode("payment_recovery_required")
                        .blockedAction(blockedAction)
                        .purchaseProductId("simulation")
                        .build());
    }

    @PostMapping
    public Result<Map<String, Object>> create(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @RequestBody(required = false) CreateSimulationRequest req) {
        ensureLogin(clerkUserId);
        requireCanCreate(clerkUserId);
        String prompt = normalizePrompt(req == null ? null : req.prompt());
        String title = titleFromPrompt(prompt);
        VerlaConversation conversation = conversationService.create(
                clerkUserId, title, "{\"mode\":\"simulation\"}", INTENT_SIMULATION);
        log.info("[Simulation] draft created cid={} user={}", conversation.getId(), clerkUserId);
        return Result.success(Map.of(
                "conversationId", VerlaConversationVO.fromPublic(conversation).getConversationId(),
                "status", "DRAFT"));
    }

    @PostMapping("/{cid}/generate")
    public Result<Map<String, Object>> generate(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid,
            @RequestBody(required = false) GenerateSimulationRequest req) {
        ensureLogin(clerkUserId);
        requireCanCreate(clerkUserId);
        String prompt = normalizePrompt(req == null ? null : req.prompt());
        VerlaConversation conversation = conversationService.getOwned(clerkUserId, cid);
        if (conversation.getPrimaryIntent() != null
                && !conversation.getPrimaryIntent().isBlank()
                && !INTENT_SIMULATION.equalsIgnoreCase(conversation.getPrimaryIntent())) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "conversation is not a simulation lab");
        }
        if (latestSimulationArtifact(cid) != null) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "simulation lab already generated");
        }
        String attachmentsJson = req == null ? null : req.attachmentsJson();
        validateAttachments(attachmentsJson, cid, clerkUserId);
        enforceRunLimits(clerkUserId);
        SendMessageCommand command = SendMessageCommand.builder()
                .conversationId(cid)
                .userId(clerkUserId)
                .text(prompt)
                .attachmentsJson(attachmentsJson)
                .skipPlanIfPossible(true)
                .forceIntent(INTENT_SIMULATION)
                .outputLanguage(req == null ? null : req.outputLanguage())
                .build();
        SendMessageResult result = turnOrchestrator.onUserMessage(command);
        log.info("[Simulation] generate dispatched cid={} turn={} session={}",
                cid, result.getTurnId(), result.getAgentSessionId());
        return Result.success(Map.of(
                "turnId", result.getTurnId(),
                "sessionId", result.getAgentSessionId(),
                "status", "QUEUED"));
    }

    @GetMapping("/{cid}")
    public Result<Map<String, Object>> status(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid) {
        ensureLogin(clerkUserId);
        VerlaConversation conversation = conversationService.getOwned(clerkUserId, cid);
        VerlaArtifact artifact = latestSimulationArtifact(cid);
        String status = resolveStatus(conversation, artifact);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("conversationId", VerlaConversationVO.fromPublic(conversation).getConversationId());
        body.put("status", status);
        body.put("title", conversation.getTitle());
        if ("FAILED".equals(status)) {
            String errorMessage = sessionErrorMessage(lastSession(conversation));
            if (errorMessage != null && !errorMessage.isBlank()) {
                body.put("errorMessage", errorMessage);
            }
        }
        if (artifact != null) {
            body.put("latestArtifact", Map.of(
                    "artifactUid", artifact.getArtifactUid(),
                    "sizeBytes", artifact.getSizeBytes() == null ? 0L : artifact.getSizeBytes(),
                    "contentAvailable", hasContent(artifact)));
        }
        return Result.success(body);
    }

    @GetMapping("/{cid}/messages")
    public Result<List<Map<String, Object>>> messages(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid) {
        ensureLogin(clerkUserId);
        conversationService.getOwned(clerkUserId, cid);
        List<VerlaMessage> rows = new ArrayList<>(messageRepository.findByCursor(cid, null, 100));
        Collections.reverse(rows);
        List<Map<String, Object>> body = rows.stream()
                .filter(m -> "user".equals(m.getRole()) || "assistant".equals(m.getRole()))
                .map(m -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", m.getId());
                    item.put("role", m.getRole());
                    item.put("text", m.getTextContent() == null ? "" : m.getTextContent());
                    item.put("scene", m.getScene());
                    boolean assistant = "assistant".equals(m.getRole());
                    item.put("streaming", assistant && isStreamingMessage(m));
                    item.put("thinking", assistant ? messageMetaText(m, "thinking") : "");
                    item.put("thinkingStreaming", assistant && messageMetaBoolean(m, "thinkingStreaming"));
                    item.put("attachmentsJson", m.getAttachmentsJson());
                    item.put("createdAt", m.getCreatedAt() == null ? null : m.getCreatedAt().toString());
                    return item;
                })
                .toList();
        return Result.success(body);
    }

    @PostMapping("/{cid}/chat")
    public Result<Map<String, Object>> chat(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid,
            @RequestBody(required = false) ChatSimulationRequest req) {
        ensureLogin(clerkUserId);
        SimulationEntitlementService.Entitlement entitlement =
                simulationEntitlementService.resolve(clerkUserId);
        if (SimulationEntitlementService.ENTITLEMENT_PAYMENT_RECOVERY.equals(entitlement.entitlement())) {
            throw paymentRecoveryRequired("simulation_chat");
        }
        if (entitlement.previewLocked()) {
            throw new BusinessException(ApiCode.SIMULATION_PASS_REQUIRED.getCode(),
                    "simulation lab pass required");
        }
        String message = normalizePrompt(req == null ? null : req.message());
        String attachmentsJson = req == null ? null : req.attachmentsJson();
        validateAttachments(attachmentsJson, cid, clerkUserId);
        conversationService.getOwned(clerkUserId, cid);
        SendMessageResult result = turnOrchestrator.startSimulationChat(
                clerkUserId, cid, message, attachmentsJson);
        return Result.success(Map.of(
                "turnId", result.getTurnId(),
                "sessionId", result.getAgentSessionId(),
                "status", "QUEUED"));
    }

    @GetMapping("/{cid}/content")
    public Result<Map<String, Object>> content(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid,
            jakarta.servlet.http.HttpServletResponse response) {
        ensureLogin(clerkUserId);
        VerlaConversation conversation = conversationService.getOwned(clerkUserId, cid);
        VerlaArtifact artifact = latestSimulationArtifact(cid);
        if (artifact == null) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND.getCode(), "simulation artifact not found");
        }
        response.setHeader("Cache-Control", "no-store");
        String html = ensureHiddenGuard(mirrorLibraries(readArtifactHtml(artifact)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("artifactUid", artifact.getArtifactUid());
        body.put("title", conversation.getTitle());
        body.put("html", html);
        body.put("meta", parseMeta(artifact.getMetaJson()));
        return Result.success(body);
    }

    @PostMapping("/{cid}/cancel")
    public Result<Void> cancel(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid) {
        ensureLogin(clerkUserId);
        VerlaConversation conversation = conversationService.getOwned(clerkUserId, cid);
        if (conversation.getLastTurnId() == null) {
            return Result.success(null);
        }
        VerlaTurn turn = turnRepository.findById(conversation.getLastTurnId());
        Long sessionId = turn == null ? null
                : (turn.getAgentSessionId() != null ? turn.getAgentSessionId() : turn.getActiveSessionId());
        if (sessionId == null) {
            return Result.success(null);
        }
        VerlaSession session = sessionRepository.findById(sessionId);
        if (session == null || !"SIMULATION".equals(session.getKind())) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "not a simulation session");
        }
        turnOrchestrator.cancelAssignmentRun(sessionId);
        return Result.success(null);
    }

    @DeleteMapping("/{cid}")
    public Result<Void> deleteDraft(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid) {
        ensureLogin(clerkUserId);
        VerlaConversation conversation = conversationService.getOwned(clerkUserId, cid);
        VerlaArtifact artifact = latestSimulationArtifact(cid);
        if (artifact != null && "READY".equalsIgnoreCase(artifact.getStatus())) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "generated simulation lab cannot be deleted");
        }
        if (activeSession(conversation) != null) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "cancel generation before deleting this lab");
        }
        conversationService.softDelete(clerkUserId, cid);
        return Result.success(null);
    }

    private void ensureLogin(String clerkUserId) {
        if (clerkUserId == null || clerkUserId.isBlank()) {
            throw new BusinessException(ApiCode.USER_NOT_LOGGED_IN);
        }
    }

    private void validateAttachments(String attachmentsJson, Long conversationId, String clerkUserId) {
        if (attachmentsJson == null || attachmentsJson.isBlank()) {
            return;
        }
        if (attachmentsJson.length() > MAX_ATTACHMENTS_JSON_CHARS) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "attachmentsJson too large");
        }
        try {
            var node = objectMapper.readTree(attachmentsJson);
            if (!node.isArray()) {
                throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "attachmentsJson must be an array");
            }
            Integer maxFiles = planEntitlementService
                    .getEffectiveEntitlements(clerkUserId)
                    .maxFiles();
            if (maxFiles != null && node.size() > maxFiles) {
                throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "at most " + maxFiles + " attachments");
            }
            for (var item : node) {
                String objectId = item.path("objectId").asText("");
                if (objectId.isBlank()) {
                    throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "attachment objectId required");
                }
                VerlaAttachment attachment = attachmentRepository.findByObjectId(objectId);
                if (attachment == null
                        || attachment.getDeletedAt() != null
                        || !conversationId.equals(attachment.getConversationId())
                        || (attachment.getUserId() != null
                        && !attachment.getUserId().equals(clerkUserId))) {
                    throw new BusinessException(ApiCode.NO_PERMISSION.getCode(),
                            "attachment does not belong to this lab");
                }
                long size = attachment.getSizeBytes() == null ? 0L : attachment.getSizeBytes();
                if (size > MAX_FILE_BYTES) {
                    throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "attachment exceeds 32 MB");
                }
            }
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "invalid attachmentsJson");
        }
    }

    /** Never admit more concurrent runs than the remaining quota, so parallel
     *  completions cannot overshoot the plan limit. */
    private int effectiveMaxActiveRuns(SimulationEntitlementService.Entitlement entitlement) {
        if (entitlement == null || entitlement.unlimited() || entitlement.remaining() == null) {
            return maxActiveRuns;
        }
        return Math.max(0, Math.min(maxActiveRuns, entitlement.remaining().intValue()));
    }

    private void enforceRunLimits(String clerkUserId) {
        SimulationEntitlementService.Entitlement entitlement =
                simulationEntitlementService.resolve(clerkUserId);
        Integer active = jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT s.id) FROM verla_sessions s "
                        + "INNER JOIN verla_conversations c ON c.id = s.conversation_id "
                        + "WHERE c.user_id = ? AND c.status <> 'deleted' AND s.kind = 'SIMULATION' "
                        + "AND s.status IN ('CREATED', 'DISPATCHING', 'RUNNING', 'CANCELLING')",
                Integer.class, clerkUserId);
        if (active != null && active >= effectiveMaxActiveRuns(entitlement)) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(),
                    "another simulation is still generating");
        }
        Integer daily = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM verla_turns t "
                        + "INNER JOIN verla_conversations c ON c.id = t.conversation_id "
                        + "WHERE c.user_id = ? AND c.status <> 'deleted' "
                        + "AND t.resolved_intent = 'SIMULATION' AND t.created_at >= ?",
                Integer.class, clerkUserId, LocalDateTime.now().minusHours(24));
        if (daily != null && daily >= MAX_DAILY_RUNS) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(),
                    "daily simulation limit reached");
        }
    }

    private VerlaSession lastSession(VerlaConversation conversation) {
        if (conversation.getLastTurnId() == null) {
            return null;
        }
        VerlaTurn turn = turnRepository.findById(conversation.getLastTurnId());
        Long sessionId = turn == null ? null
                : (turn.getAgentSessionId() != null ? turn.getAgentSessionId() : turn.getActiveSessionId());
        return sessionId == null ? null : sessionRepository.findById(sessionId);
    }

    private VerlaSession activeSession(VerlaConversation conversation) {
        VerlaSession session = lastSession(conversation);
        if (session == null || session.getStatus() == null) {
            return null;
        }
        String status = session.getStatus().toUpperCase();
        if (status.contains("SUCCEEDED") || status.contains("FAILED") || status.contains("CANCELLED")) {
            return null;
        }
        return session;
    }

    private String sessionErrorMessage(VerlaSession session) {
        if (session == null || session.getResultJson() == null || session.getResultJson().isBlank()) {
            return null;
        }
        try {
            var node = objectMapper.readTree(session.getResultJson());
            for (String key : List.of("errorMessage", "error", "message", "reason")) {
                String value = node.path(key).asText("");
                if (!value.isBlank()) {
                    return value;
                }
            }
        } catch (Exception ignored) {
            // A malformed result JSON must not break the status endpoint.
        }
        return null;
    }

    private String normalizePrompt(String raw) {
        String prompt = raw == null ? "" : raw.trim();
        if (prompt.isEmpty()) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "prompt required");
        }
        if (prompt.length() > MAX_PROMPT_CHARS) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "prompt too long");
        }
        return prompt;
    }

    private String titleFromPrompt(String prompt) {
        String oneLine = prompt.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 40 ? oneLine : oneLine.substring(0, 40);
    }

    private VerlaArtifact latestSimulationArtifact(Long conversationId) {
        List<VerlaArtifact> artifacts = artifactRepository.findByConversation(conversationId);
        return artifacts.stream()
                .filter(a -> KIND_SIMULATION_HTML.equalsIgnoreCase(a.getKind()))
                .max(Comparator.comparing(a -> a.getUpdatedAt() == null
                        ? java.time.LocalDateTime.MIN : a.getUpdatedAt()))
                .orElse(null);
    }

    private String resolveStatus(VerlaConversation conversation, VerlaArtifact artifact) {
        if (artifact != null && "READY".equalsIgnoreCase(artifact.getStatus())) {
            return "READY";
        }
        if (conversation.getLastTurnId() == null) {
            return "DRAFT";
        }
        VerlaSession session = lastSession(conversation);
        if (session == null) {
            return "QUEUED";
        }
        String s = session.getStatus() == null ? "" : session.getStatus().toUpperCase();
        if (s.contains("FAILED")) return "FAILED";
        if (s.contains("CANCEL")) return "CANCELLED";
        if (s.contains("SUCCEEDED") || s.contains("COMPLETED")) return "READY";
        if (s.contains("RUNNING")) return "GENERATING";
        if (s.contains("DISPATCH")) return "QUEUED";
        return "DRAFT";
    }

    private boolean hasContent(VerlaArtifact artifact) {
        return (artifact.getBodyOrRef() != null && !artifact.getBodyOrRef().isBlank())
                || (artifact.getContentRef() != null && !artifact.getContentRef().isBlank());
    }

    private String readArtifactHtml(VerlaArtifact artifact) {
        if (artifact.getBodyOrRef() != null && !artifact.getBodyOrRef().isBlank()) {
            return artifact.getBodyOrRef();
        }
        String ref = artifact.getContentRef();
        if (ref == null || ref.isBlank()) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND.getCode(), "simulation content missing");
        }
        String key = ref.startsWith("oss://") ? ref.substring("oss://".length()) : ref;
        int slash = key.indexOf('/');
        if (slash >= 0) {
            key = key.substring(slash + 1);
        }
        byte[] bytes = ossStorageService.getObjectBytes(key);
        if (bytes == null || bytes.length == 0) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND.getCode(), "simulation content unavailable");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * Generated pages pair a hidden fallback overlay with a class rule that sets
     * display, so the overlay covers a working 3D stage. Make the attribute win.
     */
    static String ensureHiddenGuard(String html) {
        if (html == null || html.isEmpty() || html.contains("data-verla-hidden-guard")) {
            return html;
        }
        Matcher head = HEAD_TAG.matcher(html);
        if (!head.find()) {
            return html;
        }
        return html.substring(0, head.end()) + "\n" + HIDDEN_GUARD + html.substring(head.end());
    }

    /**
     * Generated labs load pinned libraries from jsdelivr. Mirror them through our
     * own origin so the sandboxed preview works even when the viewer cannot reach
     * the CDN (the page would otherwise show "3D库加载失败").
     */
    private String mirrorLibraries(String html) {
        if (html == null || html.isEmpty() || !html.contains("https://cdn.jsdelivr.net")) {
            return html;
        }
        String base = frontendUrl == null ? "" : frontendUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.isEmpty()) {
            return html;
        }
        // CSP source expressions with a path are exact-match in Chrome; allow the
        // whole origin there while keeping library URLs under /cdn-jsdelivr.
        return html
                .replace("https://cdn.jsdelivr.net;", base + ";")
                .replace("https://cdn.jsdelivr.net", base + "/cdn-jsdelivr");
    }

    private Object parseMeta(String metaJson) {
        if (metaJson == null || metaJson.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(metaJson, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String messageMetaText(VerlaMessage message, String field) {
        String metaJson = message.getMetaJson();
        if (metaJson == null || metaJson.isBlank()) {
            return "";
        }
        try {
            return objectMapper.readTree(metaJson).path(field).asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private boolean messageMetaBoolean(VerlaMessage message, String field) {
        String metaJson = message.getMetaJson();
        if (metaJson == null || metaJson.isBlank()) {
            return false;
        }
        try {
            return objectMapper.readTree(metaJson).path(field).asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isStreamingMessage(VerlaMessage message) {
        String metaJson = message.getMetaJson();
        if (metaJson == null || metaJson.isBlank()) {
            return false;
        }
        try {
            return objectMapper.readTree(metaJson).path("streaming").asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    public record CreateSimulationRequest(String prompt) {
    }

    public record ChatSimulationRequest(String message, String attachmentsJson) {
    }

    public record GenerateSimulationRequest(
            String prompt,
            String attachmentsJson,
            String outputLanguage) {
    }
}
