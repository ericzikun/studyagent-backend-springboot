package com.studyagent.service.application.verla;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.api.ApiCode;
import com.studyagent.common.exception.BusinessException;
import com.studyagent.common.verla.enums.OutputLanguage;
import com.studyagent.common.verla.enums.VerlaConversationListSegment;
import com.studyagent.service.application.verla.dto.VerlaConversationListSlice;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.VerlaMessage;
import com.studyagent.service.domain.verla.state.IntentLifecycle;
import com.studyagent.service.domain.verla.repo.VerlaConversationRepository;
import com.studyagent.service.domain.verla.repo.VerlaMessageRepository;
import com.studyagent.service.domain.verla.state.ConversationStateMachine;
import com.studyagent.service.domain.verla.state.ConversationStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.studyagent.common.datetime.DateTimeFormats;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Verla Conversation 应用服务（PR-6 / PR-7）
 * <p>
 * 详见 docs/verla-Java侧MVP技术方案.md §11.1 / §21.1。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VerlaConversationService {

    /** workspace_json 中 Agent 输出语言偏好的 key（与 MQ payload 字段同名）。 */
    public static final String WORKSPACE_KEY_OUTPUT_LANGUAGE = "outputLanguage";
    /**
     * init 预测的 assignment 内部 output 语言（ASG-008）；不进前端，只用于后续 assignment 命令 envelope。
     */
    public static final String WORKSPACE_KEY_ASSIGNMENT_PREDICTED_OUTPUT_LANGUAGE =
            "assignmentPredictedOutputLanguage";

    private final VerlaConversationRepository conversationRepository;
    private final VerlaMessageRepository messageRepository;
    private final ConversationStateMachine conversationStateMachine;
    private final ObjectMapper objectMapper;

    @Transactional
    public VerlaConversation create(String userId, String title, String workspaceJson, String primaryIntent) {
        if (userId == null || userId.isBlank()) {
            throw new BusinessException(ApiCode.USER_NOT_LOGGED_IN);
        }
        LocalDateTime now = DateTimeFormats.now();
        String intent = primaryIntent == null || primaryIntent.isBlank() ? null : primaryIntent.trim();
        String lifecycle = intent == null
                ? IntentLifecycle.NONE.getDbValue()
                : IntentLifecycle.COMMITTED.getDbValue();
        VerlaConversation c = VerlaConversation.builder()
                .userId(userId)
                .title(title == null || title.isBlank() ? "New Task" : title)
                .status(ConversationStatus.ACTIVE.getDbValue())
                .primaryIntent(intent)
                .intentLifecycle(lifecycle)
                .workspaceJson(workspaceJson)
                .turnCount(0)
                .version(1L)
                .lastActiveAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build();
        VerlaConversation saved = conversationRepository.save(c);
        log.info("[Verla] 新建 conversation: id={}, userId={}", saved.getId(), userId);
        return saved;
    }

    /**
     * 会话分页列表（Dashboard 右侧分栏：按 segment / status 过滤 + total）。
     */
    public VerlaConversationListSlice listConversations(String userId,
                                                       int pageNo,
                                                       int pageSize,
                                                       VerlaConversationListSegment segment,
                                                       ConversationStatus statusFilter) {
        int page = Math.max(pageNo, 1);
        int size = Math.min(Math.max(pageSize, 1), 100);
        String segmentKey = segment == null ? null : segment.getQueryKey();
        String statusDb = statusFilter == null ? null : statusFilter.getDbValue();
        long total = conversationRepository.countByUserFiltered(userId, segmentKey, statusDb);
        List<VerlaConversation> rows =
                conversationRepository.findByUserFilteredPaged(userId, segmentKey, statusDb, page, size);
        return new VerlaConversationListSlice(rows, total, page, size);
    }

    /**
     * 关键词模糊搜索对话（聚合搜或按 segment 过滤）。
     * 匹配范围：对话标题 + 消息正文。
     */
    public VerlaConversationListSlice searchConversations(String userId,
                                                            String keyword,
                                                            int pageNo,
                                                            int pageSize,
                                                            VerlaConversationListSegment segment,
                                                            ConversationStatus statusFilter) {
        if (userId == null || userId.isBlank()) {
            throw new BusinessException(ApiCode.USER_NOT_LOGGED_IN);
        }
        String trimmed = keyword == null ? "" : keyword.trim();
        if (trimmed.isEmpty()) {
            throw new BusinessException(ApiCode.PARAM_VALIDATION_FAILED, "keyword is required");
        }
        if (trimmed.length() > 200) {
            throw new BusinessException(ApiCode.PARAM_VALIDATION_FAILED, "keyword too long");
        }
        int page = Math.max(pageNo, 1);
        int size = Math.min(Math.max(pageSize, 1), 100);
        String keywordPattern = escapeLikePattern(trimmed);
        String segmentKey = segment == null ? null : segment.getQueryKey();
        String statusDb = statusFilter == null ? null : statusFilter.getDbValue();
        long total = conversationRepository.countByUserKeyword(userId, keywordPattern, segmentKey, statusDb);
        List<VerlaConversation> rows =
                conversationRepository.searchByUserKeywordPaged(
                        userId, keywordPattern, segmentKey, statusDb, page, size);
        return new VerlaConversationListSlice(rows, total, page, size);
    }

    private static String escapeLikePattern(String raw) {
        return raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    /**
     * 刷新会话改动时间 last_active_at = NOW()（Recent Task 排序键）。
     * <p>触发场景：用户在任务页有新的点击、编辑页内容更新等用户可感知的活跃行为。
     * 会校验所有权；非 active 会话（archived）同样允许刷新，以便用户重新打开后回到列表前列。
     *
     * @return 刷新后的会话（携带最新 last_active_at）
     */
    @Transactional
    public VerlaConversation touchActivity(String userId, Long conversationId) {
        VerlaConversation c = getOwned(userId, conversationId);
        conversationRepository.touchActiveAt(c.getId());
        c.setLastActiveAt(DateTimeFormats.now());
        return c;
    }

    public VerlaConversation getOwned(String userId, Long conversationId) {
        VerlaConversation c = conversationRepository.findById(conversationId);
        if (c == null || ConversationStatus.fromDb(c.getStatus()) == ConversationStatus.DELETED) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND);
        }
        if (!c.getUserId().equals(userId)) {
            throw new BusinessException(ApiCode.NO_PERMISSION);
        }
        return c;
    }

    public VerlaConversation getForInternal(Long conversationId) {
        VerlaConversation c = conversationRepository.findById(conversationId);
        if (c == null || ConversationStatus.fromDb(c.getStatus()) == ConversationStatus.DELETED) {
            throw new BusinessException(ApiCode.TASK_NOT_FOUND);
        }
        return c;
    }

    @Transactional
    public VerlaConversation rename(String userId, Long conversationId, String newTitle) {
        VerlaConversation c = getOwned(userId, conversationId);
        c.setTitle(newTitle);
        c.setUpdatedAt(DateTimeFormats.now());
        return conversationRepository.save(c);
    }

    @Transactional
    public VerlaConversation archive(String userId, Long conversationId) {
        VerlaConversation c = getOwned(userId, conversationId);
        ConversationStatus next = conversationStateMachine.archive(ConversationStatus.fromDb(c.getStatus()));
        c.setStatus(next.getDbValue());
        c.setUpdatedAt(DateTimeFormats.now());
        return conversationRepository.save(c);
    }

    @Transactional
    public VerlaConversation restore(String userId, Long conversationId) {
        VerlaConversation c = getOwned(userId, conversationId);
        ConversationStatus next = conversationStateMachine.restore(ConversationStatus.fromDb(c.getStatus()));
        c.setStatus(next.getDbValue());
        c.setUpdatedAt(DateTimeFormats.now());
        return conversationRepository.save(c);
    }

    @Transactional
    public void softDelete(String userId, Long conversationId) {
        VerlaConversation c = getOwned(userId, conversationId);
        ConversationStatus next = conversationStateMachine.delete(ConversationStatus.fromDb(c.getStatus()));
        c.setStatus(next.getDbValue());
        c.setUpdatedAt(DateTimeFormats.now());
        conversationRepository.save(c);
    }

    /**
     * 历史消息游标分页（cursor=null 取最新一页；返回按 id desc 排序）
     */
    public List<VerlaMessage> listMessages(Long conversationId, Long cursor, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        return messageRepository.findByCursor(conversationId, cursor, safeLimit);
    }

    /**
     * 校验 conversation 可写（active 才允许新增 turn / message）
     */
    public VerlaConversation loadWritable(String userId, Long conversationId) {
        VerlaConversation c = getOwned(userId, conversationId);
        if (ConversationStatus.fromDb(c.getStatus()) != ConversationStatus.ACTIVE) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE);
        }
        return c;
    }

    /**
     * 解析 conversation 的 Agent 输出语言偏好（workspace_json.outputLanguage）。
     * 缺省 / 非法值回退 {@code OutputLanguage.ENGLISH}（保持现状行为）。
     */
    public String resolveOutputLanguage(VerlaConversation conv) {
        Object raw = readWorkspace(conv).get(WORKSPACE_KEY_OUTPUT_LANGUAGE);
        return OutputLanguage.fromRaw(raw == null ? null : String.valueOf(raw)).getValue();
    }

    /**
     * init 阶段预测的 assignment 内部对话语言；缺省返回 null（由 orchestrator 回退会话偏好）。
     */
    public String resolveAssignmentPredictedOutputLanguage(VerlaConversation conv) {
        if (conv == null) {
            return null;
        }
        Object raw = readWorkspace(conv).get(WORKSPACE_KEY_ASSIGNMENT_PREDICTED_OUTPUT_LANGUAGE);
        if (raw == null) {
            return null;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty()) {
            return null;
        }
        return OutputLanguage.fromRaw(text).getValue();
    }

    /**
     * 持久化 Agent 输出语言偏好到 workspace_json（merge 写回并保存）。
     * 入参允许别名 / 任意大小写，落库前归一化为规范值。
     */
    @Transactional
    public VerlaConversation setOutputLanguage(VerlaConversation conv, String raw) {
        String normalized = OutputLanguage.fromRaw(raw).getValue();
        Map<String, Object> workspace = readWorkspace(conv);
        workspace.put(WORKSPACE_KEY_OUTPUT_LANGUAGE, normalized);
        conv.setWorkspaceJson(writeWorkspace(workspace));
        conv.setUpdatedAt(DateTimeFormats.now());
        return conversationRepository.save(conv);
    }

    /**
     * 持久化 init 预测的 assignment 内部 output 语言（与 Dashboard 会话语言独立）。
     */
    @Transactional
    public VerlaConversation setAssignmentPredictedOutputLanguage(VerlaConversation conv, String raw) {
        if (conv == null) {
            return null;
        }
        String normalized = OutputLanguage.fromRaw(raw).getValue();
        Map<String, Object> workspace = readWorkspace(conv);
        workspace.put(WORKSPACE_KEY_ASSIGNMENT_PREDICTED_OUTPUT_LANGUAGE, normalized);
        conv.setWorkspaceJson(writeWorkspace(workspace));
        conv.setUpdatedAt(DateTimeFormats.now());
        return conversationRepository.save(conv);
    }

    private Map<String, Object> readWorkspace(VerlaConversation conv) {
        String raw = conv.getWorkspaceJson();
        if (raw == null || raw.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            JsonNode node = objectMapper.readTree(raw);
            if (node != null && node.isObject()) {
                Map<String, Object> map = objectMapper.convertValue(
                        node, new TypeReference<LinkedHashMap<String, Object>>() {
                        });
                return map == null ? new LinkedHashMap<>() : map;
            }
        } catch (Exception e) {
            log.warn("[Verla] workspace_json parse failed, treating as empty: convId={} error={}",
                    conv.getId(), e.getMessage());
        }
        return new LinkedHashMap<>();
    }

    private String writeWorkspace(Map<String, Object> workspace) {
        try {
            return objectMapper.writeValueAsString(workspace);
        } catch (Exception e) {
            log.warn("[Verla] workspace_json serialize failed: error={}", e.getMessage());
            return "{}";
        }
    }
}
