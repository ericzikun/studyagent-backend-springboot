package com.studyagent.service.application.verla.quota;

import com.studyagent.common.exception.InsufficientQuotaData;
import com.studyagent.common.exception.InsufficientQuotaException;
import com.studyagent.common.quota.FeatureCode;
import com.studyagent.service.domain.quota.ConsumeResult;
import com.studyagent.service.domain.quota.QuotaBalance;
import com.studyagent.service.domain.quota.QuotaDomainService;
import com.studyagent.service.domain.quota.QuotaVipAccessService;
import com.studyagent.service.domain.user.User;
import com.studyagent.service.domain.user.UserRepository;
import com.studyagent.service.domain.verla.VerlaSession;
import com.studyagent.service.domain.verla.repo.VerlaSessionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * V2 verla 链路 商业化额度门面实现。
 * <p>
 * 设计要点：
 * <ul>
 *   <li><b>复用 1.0</b>：直接调 {@code QuotaDomainService}，无新增表。</li>
 *   <li><b>同事务</b>：扣费方法标 {@code @Transactional(MANDATORY)}，强制调用方持有事务，
 *       保证「扣费 + verla_sessions 绑定 + outbox 写入」三件事原子。</li>
 *   <li><b>幂等绑定</b>：{@code verla_sessions.bindQuotaLedger} 用 {@code WHERE quota_ledger_id IS NULL}
 *       做乐观保护，并发派发只有一方成功，另一方抛 {@link IllegalStateException} 触发整事务回滚。</li>
 *   <li><b>退款幂等</b>：退款入口先按 sessionId 取 ledgerId；底层 refund 已补全幂等校验
 *       （见 {@code QuotaDomainServiceImpl.refund} 的 {@code original_ledger_id} 去重）。</li>
 *   <li><b>豁免</b>：admin / DB Quota VIP / env 白名单 / 总开关关闭。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VerlaQuotaServiceImpl implements VerlaQuotaService {

    private static final String SOURCE_TYPE_VERLA_SESSION = "verla_session";
    private static final String SOURCE_TYPE_NOTE_INFOGRAPHIC = "note_infographic";
    private static final String SOURCE_TYPE_EXAM_PREP_INFOGRAPHIC = "exam_prep_infographic";
    private static final String SOURCE_TYPE_SIMULATION_SESSION = "simulation_session";

    private final QuotaDomainService quotaDomainService;
    private final UserRepository userRepository;
    private final VerlaSessionRepository sessionRepository;
    private final VerlaQuotaWordCounter wordCounter;
    private final QuotaVipAccessService quotaVipAccessService;

    /** 总开关：false 时全部豁免，方便灰度上线 / 紧急关停。 */
    @Value("${verla.quota.enabled:true}")
    private boolean quotaEnabled;

    /**
     * 紧急兜底白名单（env）。日常开通请写 {@code quota_vip_users} 表，无需重启。
     * 与 1.0 {@code humanizer.whitelist-user-ids} 独立。
     */
    @Value("${verla.quota.whitelist-user-ids:}")
    private List<String> whitelistUserIds;

    // ===================================================================
    //  豁免判定
    // ===================================================================

    @Override
    public boolean isQuotaExempt(String clerkUserId) {
        if (!quotaEnabled) {
            return true;
        }
        return isCommercialExempt(clerkUserId);
    }

    @Override
    public boolean isCommercialExempt(String clerkUserId) {
        if (clerkUserId == null || clerkUserId.isBlank()) {
            return false;
        }
        boolean isAdmin = userRepository.findByClerkUserId(clerkUserId)
                .map(User::getIsAdmin)
                .orElse(false);
        if (Boolean.TRUE.equals(isAdmin)) {
            return true;
        }
        if (quotaVipAccessService.isQuotaVip(clerkUserId)) {
            return true;
        }
        return whitelistUserIds != null && whitelistUserIds.contains(clerkUserId);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public NoteInfographicReservation reserveForNoteInfographic(VerlaQuotaContext ctx) {
        return reserveForNoteInfographic(ctx, false);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public NoteInfographicReservation reserveForNoteInfographic(VerlaQuotaContext ctx, boolean throwIfInsufficient) {
        return reserveForInfographic(ctx, FeatureCode.NOTE_INFOGRAPHIC, SOURCE_TYPE_NOTE_INFOGRAPHIC, throwIfInsufficient);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public NoteInfographicReservation reserveForExamPrepInfographic(VerlaQuotaContext ctx, boolean throwIfInsufficient) {
        return reserveForInfographic(ctx, FeatureCode.EXAM_PREP_INFOGRAPHIC, SOURCE_TYPE_EXAM_PREP_INFOGRAPHIC, throwIfInsufficient);
    }

    private NoteInfographicReservation reserveForInfographic(
            VerlaQuotaContext ctx,
            FeatureCode feature,
            String sourceType,
            boolean throwIfInsufficient) {
        if (ctx == null || ctx.sessionId() == null) {
            throw new IllegalArgumentException("VerlaQuotaContext.sessionId is required");
        }
        if (isQuotaExempt(ctx.clerkUserId())) {
            log.info("[VerlaQuota] {} exempt: userId={}, sessionId={}",
                    feature.getCode(), ctx.clerkUserId(), ctx.sessionId());
            return NoteInfographicReservation.exempt();
        }
        if (!quotaDomainService.canConsume(ctx.clerkUserId(), feature.getCode(), 1L)) {
            log.info("[VerlaQuota] {} insufficient: userId={}, sessionId={}",
                    feature.getCode(), ctx.clerkUserId(), ctx.sessionId());
            if (throwIfInsufficient) {
                throwInfographicInsufficient(ctx.clerkUserId(), feature);
            }
            return NoteInfographicReservation.insufficient();
        }

        Map<String, Object> biz = baseBizContext(ctx);
        biz.put("charged_mode", "per_image");
        ConsumeResult cr = quotaDomainService.consume(
                ctx.clerkUserId(),
                feature.getCode(),
                1L,
                sourceType,
                String.valueOf(ctx.sessionId()),
                biz,
                infographicIdempotencyKey(ctx, feature));
        boolean bound = sessionRepository.bindQuotaLedger(ctx.sessionId(), cr.ledgerId(), 1L);
        if (!bound) {
            VerlaSession current = sessionRepository.findById(ctx.sessionId());
            Long alreadyBound = current == null ? null : current.getQuotaLedgerId();
            log.error("[VerlaQuota] {} duplicate consume: sessionId={}, newLedgerId={}, existingLedgerId={}",
                    feature.getCode(), ctx.sessionId(), cr.ledgerId(), alreadyBound);
            throw new IllegalStateException(
                    "Concurrent " + feature.getCode() + " billing detected: sessionId=" + ctx.sessionId()
                            + ", existingLedgerId=" + alreadyBound);
        }
        log.info("[VerlaQuota] {} reserved: userId={}, sessionId={}, ledgerId={}",
                feature.getCode(), ctx.clerkUserId(), ctx.sessionId(), cr.ledgerId());
        return NoteInfographicReservation.reserved(cr.ledgerId());
    }

    private void throwInfographicInsufficient(String clerkUserId, FeatureCode feature) {
        QuotaBalance balance = quotaDomainService.getUserQuota(
                clerkUserId, feature.getCode());
        throw new InsufficientQuotaException(
                "Insufficient quota for " + feature.getCode() + ", required=1, available="
                        + balance.totalAvailable(),
                InsufficientQuotaData.builder()
                        .clerkUserId(clerkUserId)
                        .featureCode(balance.featureCode())
                        .featureName(balance.featureName())
                        .purchaseProductId(purchaseProductId(feature))
                        .blockedAction(blockedAction(feature))
                        .quotaUnit(balance.quotaUnit())
                        .freeBalance(balance.freeBalance())
                        .freePeriodTotal(balance.freePeriodTotal())
                        .paidBalance(balance.paidBalance())
                        .totalAvailable(balance.totalAvailable())
                        .totalWords(1)
                        .build());
    }

    private String infographicIdempotencyKey(VerlaQuotaContext ctx, FeatureCode feature) {
        String prefix = feature == FeatureCode.EXAM_PREP_INFOGRAPHIC
                ? "exam-prep-infographic"
                : "note-infographic";
        if (ctx.requestId() != null && !ctx.requestId().isBlank()) {
            return prefix + "-request:" + ctx.requestId().trim();
        }
        return prefix + ":" + ctx.conversationId() + ":" + ctx.turnId();
    }

    @Override
    public void assertSufficientForAssignmentRun(String clerkUserId, Long turnId) {
        // 与 consumeInternal 的第 0 步一致：同 turn 已扣费时只会复用 ledger，不会再消费。
        if (findChargedSessionForTurn(turnId).isPresent()) {
            return;
        }
        if (isQuotaExempt(clerkUserId)) {
            return;
        }
        if (!quotaDomainService.canConsume(clerkUserId, FeatureCode.TASK_CREATE.getCode(), 1)) {
            QuotaBalance balance = quotaDomainService.getUserQuota(clerkUserId, FeatureCode.TASK_CREATE.getCode());
            throw new InsufficientQuotaException(
                    "Insufficient quota for assignment clarify, required=1, available="
                            + balance.totalAvailable(),
                    InsufficientQuotaData.builder()
                            .clerkUserId(clerkUserId)
                            .featureCode(balance.featureCode())
                            .featureName(balance.featureName())
                            .purchaseProductId("assignment")
                            .blockedAction("assignment_generate")
                            .quotaUnit(balance.quotaUnit())
                            .freeBalance(balance.freeBalance())
                            .freePeriodTotal(balance.freePeriodTotal())
                            .paidBalance(balance.paidBalance())
                            .totalAvailable(balance.totalAvailable())
                            .totalWords(1)
                            .build());
        }
    }

    // ===================================================================
    //  扣费
    // ===================================================================

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public VerlaQuotaConsumeResult consumeForAssignmentRun(VerlaQuotaContext ctx) {
        Map<String, Object> biz = baseBizContext(ctx);
        return consumeInternal(ctx, FeatureCode.TASK_CREATE, 1L, biz);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public VerlaQuotaConsumeResult consumeForDetection(VerlaQuotaContext ctx, String text) {
        Map<String, Object> biz = baseBizContext(ctx);
        long words = resolveChargeableWords(text);
        biz.put("charged_mode", "per_words");
        biz.put("word_count", words);
        return consumeInternal(ctx, FeatureCode.AI_DETECTION, words, biz);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public VerlaQuotaConsumeResult consumeForHumanizer(VerlaQuotaContext ctx, String text) {
        Map<String, Object> biz = baseBizContext(ctx);
        long words = resolveChargeableWords(text);
        biz.put("charged_mode", "per_words");
        biz.put("word_count", words);
        return consumeInternal(ctx, FeatureCode.HUMANIZER, words, biz);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void inheritAssignmentQuotaLedger(Long targetSessionId, Long turnId) {
        if (targetSessionId == null || turnId == null) {
            return;
        }
        VerlaSession target = sessionRepository.findById(targetSessionId);
        if (target == null || target.getQuotaLedgerId() != null) {
            return;
        }
        findChargedSessionForTurn(turnId).ifPresent(charged -> {
            boolean bound = sessionRepository.bindQuotaLedger(
                    targetSessionId, charged.getQuotaLedgerId(), charged.getQuotaAmount());
            if (bound) {
                log.info("[VerlaQuota] inherited ledger: targetSessionId={}, turnId={}, ledgerId={}",
                        targetSessionId, turnId, charged.getQuotaLedgerId());
            }
        });
    }

    private VerlaQuotaConsumeResult consumeInternal(
            VerlaQuotaContext ctx,
            FeatureCode feature,
            long amount,
            Map<String, Object> bizContext) {

        if (ctx == null || ctx.sessionId() == null) {
            throw new IllegalArgumentException("VerlaQuotaContext.sessionId is required");
        }

        // 0) 同 turn 已扣费 → 仅绑定既有 ledger，避免 finalize 重试双扣
        if (ctx.turnId() != null && feature == FeatureCode.TASK_CREATE) {
            Optional<VerlaSession> charged = findChargedSessionForTurn(ctx.turnId());
            if (charged.isPresent()) {
                VerlaSession existing = charged.get();
                boolean bound = sessionRepository.bindQuotaLedger(
                        ctx.sessionId(), existing.getQuotaLedgerId(), existing.getQuotaAmount());
                if (!bound) {
                    VerlaSession current = sessionRepository.findById(ctx.sessionId());
                    Long alreadyBound = current == null ? null : current.getQuotaLedgerId();
                    if (alreadyBound == null) {
                        throw new IllegalStateException(
                                "Failed to bind existing assignment quota ledger: sessionId="
                                        + ctx.sessionId() + ", turnId=" + ctx.turnId());
                    }
                }
                log.info("[VerlaQuota] reused turn ledger: sessionId={}, turnId={}, ledgerId={}",
                        ctx.sessionId(), ctx.turnId(), existing.getQuotaLedgerId());
                return VerlaQuotaConsumeResult.of(existing.getQuotaLedgerId(), existing.getQuotaAmount());
            }
        }

        // 1) admin / Quota VIP / env 白名单 / 配额关闭 → 直接放行
        if (isQuotaExempt(ctx.clerkUserId())) {
            log.info("[VerlaQuota] exempt: feature={}, userId={}, sessionId={}",
                    feature.getCode(), ctx.clerkUserId(), ctx.sessionId());
            return VerlaQuotaConsumeResult.exempted();
        }

        // 2) 余额校验失败 → 抛 InsufficientQuotaException，由 GlobalExceptionHandler 包装
        if (!quotaDomainService.canConsume(ctx.clerkUserId(), feature.getCode(), amount)) {
            QuotaBalance balance = quotaDomainService.getUserQuota(ctx.clerkUserId(), feature.getCode());
            throw new InsufficientQuotaException(
                    "Insufficient quota for " + feature.getCode()
                            + ", required=" + amount
                            + ", available=" + balance.totalAvailable(),
                    InsufficientQuotaData.builder()
                            .clerkUserId(ctx.clerkUserId())
                            .featureCode(balance.featureCode())
                            .featureName(balance.featureName())
                            .purchaseProductId(purchaseProductId(feature))
                            .blockedAction(blockedAction(feature))
                            .quotaUnit(balance.quotaUnit())
                            .freeBalance(balance.freeBalance())
                            .freePeriodTotal(balance.freePeriodTotal())
                            .paidBalance(balance.paidBalance())
                            .totalAvailable(balance.totalAvailable())
                            .totalWords((int) Math.min(Integer.MAX_VALUE, amount))
                            .build());
        }

        // 3) 真扣费（事务由调用方持有）
        ConsumeResult cr = quotaDomainService.consume(
                ctx.clerkUserId(),
                feature.getCode(),
                amount,
                SOURCE_TYPE_VERLA_SESSION,
                String.valueOf(ctx.sessionId()),
                bizContext,
                buildConsumeIdempotencyKey(ctx, feature));

        // 4) 回填 verla_sessions.quota_ledger_id（乐观锁，避免并发派发双扣）
        boolean bound = sessionRepository.bindQuotaLedger(ctx.sessionId(), cr.ledgerId(), amount);
        if (!bound) {
            // 并发：另一方已经扣过且绑定。当前事务必须回滚，否则会产生重复扣费。
            VerlaSession s = sessionRepository.findById(ctx.sessionId());
            Long alreadyBound = s == null ? null : s.getQuotaLedgerId();
            log.error("[VerlaQuota] duplicate consume detected, rolling back: sessionId={}, newLedgerId={}, existingLedgerId={}",
                    ctx.sessionId(), cr.ledgerId(), alreadyBound);
            throw new IllegalStateException(
                    "Concurrent verla session billing detected: sessionId=" + ctx.sessionId()
                            + ", existingLedgerId=" + alreadyBound);
        }

        log.info("[VerlaQuota] consumed: feature={}, userId={}, sessionId={}, amount={}, ledgerId={}",
                feature.getCode(), ctx.clerkUserId(), ctx.sessionId(), amount, cr.ledgerId());

        return VerlaQuotaConsumeResult.of(cr.ledgerId(), amount);
    }

    private long resolveChargeableWords(String text) {
        long words = wordCounter.countWords(text);
        return Math.max(words, 1L);
    }

    private String buildConsumeIdempotencyKey(VerlaQuotaContext ctx, FeatureCode feature) {
        if (ctx == null || feature == null) {
            return null;
        }
        if (feature == FeatureCode.TASK_CREATE && ctx.conversationId() != null) {
            return "assignment:" + ctx.conversationId() + ":generate";
        }
        return null;
    }

    private String purchaseProductId(FeatureCode feature) {
        if (feature == FeatureCode.AI_DETECTION) {
            return "ai_detection";
        }
        if (feature == FeatureCode.HUMANIZER) {
            return "humanizer";
        }
        if (feature == FeatureCode.NOTE_INFOGRAPHIC) {
            return "note_infographic";
        }
        if (feature == FeatureCode.EXAM_PREP_INFOGRAPHIC) {
            return "exam_prep_infographic";
        }
        return "assignment";
    }

    private String blockedAction(FeatureCode feature) {
        if (feature == FeatureCode.AI_DETECTION) {
            return "ai_detection_start";
        }
        if (feature == FeatureCode.HUMANIZER) {
            return "humanizer_start";
        }
        if (feature == FeatureCode.NOTE_INFOGRAPHIC) {
            return "note_infographic_generate";
        }
        if (feature == FeatureCode.EXAM_PREP_INFOGRAPHIC) {
            return "exam_prep_infographic_generate";
        }
        return "assignment_generate";
    }

    // ===================================================================
    //  退款
    // ===================================================================

    @Override
    @Transactional
    public void refundBySessionId(Long sessionId, String reason) {
        if (sessionId == null) {
            return;
        }
        VerlaSession s = sessionRepository.findById(sessionId);
        if (s == null) {
            log.debug("[VerlaQuota] refund skip: session not found, sessionId={}", sessionId);
            return;
        }
        Long ledgerId = s.getQuotaLedgerId();
        if (ledgerId == null && s.getTurnId() != null) {
            ledgerId = findChargedSessionForTurn(s.getTurnId())
                    .map(VerlaSession::getQuotaLedgerId)
                    .orElse(null);
        }
        if (ledgerId == null) {
            // 未扣过费（admin / Quota VIP / 白名单 / 配额关闭），无需退款
            return;
        }
        try {
            quotaDomainService.refund(ledgerId, reason == null ? "verla_session_terminated" : reason);
            log.info("[VerlaQuota] refunded: sessionId={}, ledgerId={}, reason={}",
                    sessionId, ledgerId, reason);
        } catch (Exception ex) {
            // 已经 refund / ledger 已被处理：QuotaDomainServiceImpl.refund 内部幂等校验已兜底，
            // 这里只对未预期异常（如 SQL 故障）告警，不抛出，避免影响 turn 状态推进。
            log.warn("[VerlaQuota] refund skipped (already refunded or unknown error): sessionId={}, ledgerId={}, reason={}, err={}",
                    sessionId, ledgerId, reason, ex.getMessage());
        }
    }

    // ===================================================================
    //  helpers
    // ===================================================================

    private Optional<VerlaSession> findChargedSessionForTurn(Long turnId) {
        if (turnId == null) {
            return Optional.empty();
        }
        return sessionRepository.findByTurn(turnId).stream()
                .filter(session -> session.getQuotaLedgerId() != null)
                .findFirst();
    }

    private Map<String, Object> baseBizContext(VerlaQuotaContext ctx) {
        Map<String, Object> biz = new HashMap<>();
        biz.put("verla_session_id", ctx.sessionId());
        if (ctx.conversationId() != null) biz.put("conversation_id", ctx.conversationId());
        if (ctx.turnId() != null) biz.put("turn_id", ctx.turnId());
        if (ctx.userMessageId() != null) biz.put("user_message_id", ctx.userMessageId());
        if (ctx.intent() != null && !ctx.intent().isBlank()) biz.put("intent", ctx.intent());
        return biz;
    }

    @Override
    public Long recordSimulationUsage(String clerkUserId, Long sessionId, String title) {
        if (clerkUserId == null || clerkUserId.isBlank() || sessionId == null) {
            return null;
        }
        try {
            Map<String, Object> bizContext = new HashMap<>();
            bizContext.put("session_id", sessionId);
            if (title != null && !title.isBlank()) {
                bizContext.put("title", title);
            }
            return quotaDomainService.recordUsageLedger(
                    clerkUserId,
                    FeatureCode.SIMULATION.getCode(),
                    1L,
                    SOURCE_TYPE_SIMULATION_SESSION,
                    String.valueOf(sessionId),
                    bizContext,
                    SOURCE_TYPE_SIMULATION_SESSION + ":" + sessionId);
        } catch (Exception e) {
            log.warn("Simulation 使用流水写入失败: sessionId={}, clerkUserId={}", sessionId, clerkUserId, e);
            return null;
        }
    }
}
