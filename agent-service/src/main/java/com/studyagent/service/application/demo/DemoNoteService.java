package com.studyagent.service.application.demo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.analytics.AnalyticsEvents;
import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.common.api.ApiCode;
import com.studyagent.common.exception.BusinessException;
import com.studyagent.common.verla.enums.OutputLanguage;
import com.studyagent.common.verla.id.VerlaPublicId;
import com.studyagent.common.verla.id.VerlaPublicIdCodec;
import com.studyagent.common.verla.id.VerlaPublicIdType;
import com.studyagent.service.application.demo.dto.NoteTurnPreparation;
import com.studyagent.service.application.verla.VerlaConversationService;
import com.studyagent.service.domain.demo.note.NoteConversation;
import com.studyagent.service.domain.demo.note.NoteMessage;
import com.studyagent.service.domain.demo.note.repo.DemoNoteRepository;
import com.studyagent.service.domain.demo.note.repo.DemoNoteRepository.Change;
import com.studyagent.service.domain.verla.VerlaAttachment;
import com.studyagent.service.domain.verla.repo.VerlaAttachmentRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 笔记 demo 业务服务：会话编排（素材提交 / 后续对话 / 结果回填）。
 * <p>解析、归纳与「是否要改文档」的判断都在 verla_agent（MQ 命令），事件回流走主线
 * Verla 通道；本服务只维护 demo 自己的会话行、回合消息与产物。
 */
@Slf4j
@Service
public class DemoNoteService {

    /**
     * 主线 verla_conversations.primary_intent 取值。
     * <p>必须非空且不属于任何已知分栏，否则 VerlaConversationMapper 会把
     * {@code primary_intent IS NULL OR = ''} 的会话归进 Dashboard 的作业分栏。
     */
    private static final String PRIMARY_INTENT_NOTE = "NOTE_MAKER";

    public static final String SOURCE_TYPE_FILE = "file";
    public static final String SOURCE_TYPE_TEXT = "text";
    public static final String SOURCE_TYPE_YOUTUBE = "youtube";
    public static final String SOURCE_TYPE_FILE_YOUTUBE = "file_youtube";

    private static final List<String> EXAM_REFERENCE_KEYS =
            List.of("sample", "syllabus", "weakness", "rubric");
    private static final int EXAM_REFERENCE_TEXT_MAX_CHARS = 2_000;
    private static final int EXAM_REFERENCE_FILENAME_MAX_CHARS = 255;

    private static final String QUIZ_ATTEMPT_STATUS_GRADING = "GRADING";
    private static final String QUIZ_ATTEMPT_STATUS_GRADED = "GRADED";
    private static final String QUIZ_ATTEMPT_STATUS_FAILED = "FAILED";
    public static final int MAX_QUIZ_QUESTIONS = 50;

    private static final String YOUTUBE_SOURCE_TITLE = "YouTube 视频";
    /** watch / shorts / embed / live / youtu.be 都归一成 11 位 video id。 */
    private static final Pattern MARKDOWN_HEADING_PATTERN =
            Pattern.compile("^(#{1,6})\\s+(.+?)\\s*$");
    private static final Pattern YOUTUBE_URL_PATTERN = Pattern.compile(
            "^https?://(?:www\\.|m\\.)?"
                    + "(?:youtube\\.com/(?:watch\\?(?:[^#]*&)?v=|shorts/|embed/|live/|v/)|youtu\\.be/)"
                    + "([0-9A-Za-z_-]{11}).*$",
            Pattern.CASE_INSENSITIVE);

    public static final String STATUS_DRAFT = "draft";
    public static final String STATUS_GENERATING = "generating";
    public static final String STATUS_COMPLETED = "completed";
    public static final String STATUS_FAILED = "failed";

    /** 播客音频预生成状态（blog_audio_status）。 */
    public static final String BLOG_AUDIO_PROCESSING = "PROCESSING";
    public static final String BLOG_AUDIO_READY = "READY";
    public static final String BLOG_AUDIO_FAILED = "FAILED";

    private static final String DRAFT_TITLE = "未命名笔记";
    private static final int TITLE_MAX_LENGTH = 60;
    private static final int COURSE_NAME_MAX_LENGTH = 255;
    /** 附件的原始文件名（列宽同 092 的 VARCHAR(255)）。 */
    private static final int ATTACHMENT_FILENAME_MAX_LENGTH = 255;
    /** 笔记输出语言码（列宽同 092 的 VARCHAR(32)）。 */
    private static final int OUTPUT_LANGUAGE_MAX_LENGTH = 32;
    /** 历史列表单页上限（单用户记录量小，暂不做游标分页）。 */
    private static final int MAX_LIST_LIMIT = 100;

    /** 快照带回的消息条数上限（对话栏展示用；单会话消息量小）。 */
    private static final int SNAPSHOT_MESSAGE_LIMIT = 200;
    /** history 双预算：条数 + 字符数。两个都必须有，否则「20 条超长消息」会撑爆信封。 */
    private static final int HISTORY_MAX_MESSAGES = 20;
    private static final int HISTORY_MAX_CHARS = 12_000;

    /** 学习目标是用户自由文本（也兼容旧枚举码）；空值给默认目标。 */
    private static final int LEARNING_GOAL_MAX_CHARS = 120;
    private static final String LEARNING_GOAL_DEFAULT = "none";

    /** 知识图风格：classic / game_hud / hand_comic / mii_3d；未知值回落 classic。 */
    public static final String INFOGRAPHIC_STYLE_CLASSIC = "classic";
    /** 知识图独立状态：NONE / GENERATING / READY / FAILED / QUOTA_EXHAUSTED。 */
    public static final String INFOGRAPHIC_STATUS_NONE = "NONE";
    public static final String INFOGRAPHIC_STATUS_GENERATING = "GENERATING";
    public static final String INFOGRAPHIC_STATUS_READY = "READY";
    public static final String INFOGRAPHIC_STATUS_FAILED = "FAILED";
    public static final String INFOGRAPHIC_STATUS_QUOTA_EXHAUSTED = "QUOTA_EXHAUSTED";
    private static final Set<String> INFOGRAPHIC_STATUSES = Set.of(
            INFOGRAPHIC_STATUS_NONE, INFOGRAPHIC_STATUS_GENERATING, INFOGRAPHIC_STATUS_READY,
            INFOGRAPHIC_STATUS_FAILED, INFOGRAPHIC_STATUS_QUOTA_EXHAUSTED);
    private static final Set<String> INFOGRAPHIC_STYLES = Set.of(
            INFOGRAPHIC_STYLE_CLASSIC, "game_hud", "hand_comic", "mii_3d");
    /** 首轮可勾选的扩展功能（含 Exam Prep 独立入口标记）；顺序即落库顺序。 */
    private static final List<String> NOTE_FEATURES =
            List.of("mindmap", "podcast", "quiz", "infographic", "exam_prep");

    /**
     * 文本类输入的 UTF-8 字节上限（粘贴素材与单轮用户消息共用）。
     * <p>{@code mq_outbox.payload} 仍是 TEXT（65535 字节，见 026），而文本会整段进
     * {@code cmd.note.generate} 信封 —— 超限会让派发直接抛 MysqlDataTruncation。
     * 这里在 API 边界拦截，给出可执行的提示。
     */
    private static final int MAX_INPUT_TEXT_BYTES = 60_000;

    /** 引用历史笔记：最多几条、每条截多少、总量上限（MQ payload 是 TEXT 列，必须双预算）。 */
    private static final int REFERENCED_NOTE_MAX_COUNT = 5;
    private static final int REFERENCED_NOTE_EXCERPT_CHARS = 3_000;
    private static final int REFERENCED_NOTES_TOTAL_CHARS = 8_000;

    private final DemoNoteRepository repo;
    private final VerlaConversationService verlaConversationService;
    private final ObjectMapper objectMapper;
    private final AnalyticsService analyticsService;
    private final VerlaAttachmentRepository attachmentRepository;

    public DemoNoteService(DemoNoteRepository repo,
                           VerlaConversationService verlaConversationService,
                           ObjectMapper objectMapper,
                           AnalyticsService analyticsService) {
        this(repo, verlaConversationService, objectMapper, analyticsService, null);
    }

    @Autowired
    public DemoNoteService(DemoNoteRepository repo,
                           VerlaConversationService verlaConversationService,
                           ObjectMapper objectMapper,
                           AnalyticsService analyticsService,
                           VerlaAttachmentRepository attachmentRepository) {
        this.repo = repo;
        this.verlaConversationService = verlaConversationService;
        this.objectMapper = objectMapper;
        this.analyticsService = analyticsService;
        this.attachmentRepository = attachmentRepository;
    }

    // ============ 会话 ============

    /** 进入页面时的会话分配：复用最近的草稿，没有才新建（并在同事务建主线会话）。 */
    @Transactional
    public NoteConversation getOrCreateDraft(String clerkUserId, String outputLanguage) {
        NoteConversation draft = repo.findLatestDraft(clerkUserId).orElse(null);
        if (draft != null) {
            if (draft.getVerlaConversationId() == null) {
                draft.setVerlaConversationId(linkVerlaConversation(clerkUserId, draft.getTitle()));
                draft = repo.saveConversation(draft, Change.LINK);
            }
            return draft;
        }
        return createConversation(clerkUserId, outputLanguage);
    }

    /** 解析会话标识：纯数字按 demo 主键（迁移期旧链接），{@code vc_*} 按主线 public id 反查。 */
    public Long resolveConversationId(String clerkUserId, String identifier) {
        String raw = identifier == null ? "" : identifier.trim();
        if (raw.isEmpty()) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "会话标识不能为空");
        }
        if (raw.chars().allMatch(Character::isDigit)) {
            return getOwned(clerkUserId, Long.valueOf(raw)).getId();
        }
        Long verlaConversationId = VerlaPublicIdCodec.tryDecode(raw)
                .filter(publicId -> publicId.type() == VerlaPublicIdType.CONVERSATION)
                .map(VerlaPublicId::internalId)
                .orElseThrow(() -> new BusinessException(ApiCode.PARAM_ERROR.getCode(), "会话标识非法: " + raw));
        NoteConversation linked = repo.findByVerlaConversationId(verlaConversationId)
                .orElseThrow(() -> new BusinessException(ApiCode.NO_PERMISSION.getCode(), "会话不存在或无权访问"));
        return getOwned(clerkUserId, linked.getId()).getId();
    }

    public NoteConversation getOwned(String clerkUserId, Long conversationId) {
        return repo.getOwnedConversation(clerkUserId, conversationId)
                .orElseThrow(() -> new BusinessException(ApiCode.NO_PERMISSION.getCode(), "会话不存在或无权访问"));
    }

    /** 历史笔记列表：只列已提交过素材的记录，按最近活动倒序。 */
    public List<NoteConversation> listProcessedConversations(String clerkUserId, int limit) {
        return repo.listProcessedConversations(clerkUserId, Math.min(Math.max(limit, 1), MAX_LIST_LIMIT));
    }

    /** 对话栏消息（旧→新）。 */
    public List<NoteMessage> listMessages(Long conversationId) {
        return repo.listRecentMessages(conversationId, SNAPSHOT_MESSAGE_LIMIT);
    }

    /**
     * 本轮是否为首轮：请求带素材（objectId / 粘贴文本 / YouTube 链接）即首轮。
     * <p>Python 侧用同一判据（payload 带 objectId/inputText/youtubeUrl）；两处必须一致，
     * 否则会出现「Java 以为后续轮、Python 以为首轮」地重复解析素材。
     */
    public static boolean isFirstTurnInput(String sourceType, String objectId, String text) {
        return isFirstTurnInput(sourceType, objectId, text, null);
    }

    public static boolean isFirstTurnInput(String sourceType, String objectId, String text, String youtubeUrl) {
        return blankToNull(objectId) != null
                || blankToNull(text) != null
                || blankToNull(youtubeUrl) != null;
    }

    private NoteConversation createConversation(String clerkUserId, String outputLanguage) {
        NoteConversation c = new NoteConversation();
        c.setClerkUserId(clerkUserId);
        c.setTitle(DRAFT_TITLE);
        c.setStatus(STATUS_DRAFT);
        c.setInfographicStatus(INFOGRAPHIC_STATUS_NONE);
        c.setVerlaConversationId(linkVerlaConversation(clerkUserId, DRAFT_TITLE, outputLanguage));
        LocalDateTime now = LocalDateTime.now();
        c.setCreatedAt(now);
        c.setUpdatedAt(now);
        return repo.saveConversation(c, Change.CREATE);
    }

    /**
     * 建主线 verla_conversations 行并返回其 id。
     * <p>输出语言写进 workspace_json（key 与 MQ payload 字段同名），派发时
     * {@code resolveOutputLanguage} 直接可用；demo 面向中文用户，缺省 chinese。
     */
    private Long linkVerlaConversation(String clerkUserId, String title) {
        return linkVerlaConversation(clerkUserId, title, null);
    }

    private Long linkVerlaConversation(String clerkUserId, String title, String outputLanguage) {
        Map<String, Object> workspace = new LinkedHashMap<>();
        workspace.put(
                VerlaConversationService.WORKSPACE_KEY_OUTPUT_LANGUAGE,
                OutputLanguage.fromRaw(outputLanguage).getValue());
        String workspaceJson;
        try {
            workspaceJson = objectMapper.writeValueAsString(workspace);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize note workspace json", e);
        }
        Long verlaConversationId = verlaConversationService
                .create(clerkUserId, title, workspaceJson, PRIMARY_INTENT_NOTE)
                .getId();
        log.info("[Notes] 绑定主线会话: clerkUserId={}, verlaConversationId={}", clerkUserId, verlaConversationId);
        return verlaConversationId;
    }

    // ============ 回合准备 ============

    /**
     * 首轮准备：落素材 + 清空上一轮对话 + 把 query 落成第 1 条用户消息。
     * <p>清空消息是必要的：重新提交素材意味着旧的产物基线与对话上下文都作废，
     * 而 noteMd/noteVersion 同样被重置 —— 二者必须一起走，否则 history 会指向不存在的旧笔记。
     */
    @Transactional
    public NoteTurnPreparation prepareFirstTurn(String clerkUserId, Long conversationId,
                                                String sourceType, String objectId,
                                                String text, String filename,
                                                String courseName, String learningGoal,
                                                String outputLanguage, String query) {
        return prepareFirstTurn(clerkUserId, conversationId, sourceType, objectId, text, filename,
                courseName, learningGoal, outputLanguage, query, null, null);
    }

    public NoteTurnPreparation prepareFirstTurn(String clerkUserId, Long conversationId,
                                                String sourceType, String objectId,
                                                String text, String filename,
                                                String courseName, String learningGoal,
                                                String outputLanguage, String query,
                                                String infographicStyle) {
        return prepareFirstTurn(clerkUserId, conversationId, sourceType, objectId, text, filename,
                courseName, learningGoal, outputLanguage, query, infographicStyle, null);
    }

    public NoteTurnPreparation prepareFirstTurn(String clerkUserId, Long conversationId,
                                                String sourceType, String objectId,
                                                String text, String filename,
                                                String courseName, String learningGoal,
                                                String outputLanguage, String query,
                                                String infographicStyle, List<String> features) {
        return prepareFirstTurn(clerkUserId, conversationId, sourceType, objectId, text, filename,
                courseName, learningGoal, outputLanguage, query, infographicStyle, features, null, null);
    }

    @Transactional
    public NoteTurnPreparation prepareFirstTurn(String clerkUserId, Long conversationId,
                                                String sourceType, String objectId,
                                                String text, String filename,
                                                String courseName, String learningGoal,
                                                String outputLanguage, String query,
                                                String infographicStyle, List<String> features,
                                                String youtubeUrl, Map<String, Object> examReferences) {
        NoteConversation input = prepareSource(clerkUserId, sourceType, objectId, text, filename,
                courseName, learningGoal, outputLanguage, query, infographicStyle, features, youtubeUrl, examReferences);
        return saveFirstTurn(clerkUserId, conversationId, input, query);
    }

    // 只构造本次输入，不写入会话。附件校验和引用解析在获取行锁前完成。
    public NoteConversation prepareSource(String clerkUserId, String sourceType, String objectId,
                                          String text, String filename, String courseName, String learningGoal,
                                          String outputLanguage, String query, String infographicStyle,
                                          List<String> features, String youtubeUrl, Map<String, Object> examReferences) {
        NoteConversation c = new NoteConversation();
        String rawYoutubeUrl = blankToNull(youtubeUrl);
        String normalizedType = normalizeSourceType(sourceType, objectId, text, rawYoutubeUrl);
        if (SOURCE_TYPE_FILE_YOUTUBE.equals(normalizedType)) {
            String trimmedObjectId = objectId.trim();
            validateAttachmentOwnership(clerkUserId, trimmedObjectId);
            String normalizedYoutube = normalizeYoutubeUrl(rawYoutubeUrl);
            ensureTextFitsCommandPayload(normalizedYoutube, "YouTube 链接");
            c.setSourceType(SOURCE_TYPE_FILE_YOUTUBE);
            c.setAttachmentObjectId(trimmedObjectId);
            c.setAttachmentFilename(truncateToNull(filename, ATTACHMENT_FILENAME_MAX_LENGTH));
            c.setYoutubeUrl(normalizedYoutube);
            c.setInputText(null);
            c.setTitle(truncate(filename == null || filename.isBlank() ? YOUTUBE_SOURCE_TITLE : filename.trim(),
                    TITLE_MAX_LENGTH));
        } else if (SOURCE_TYPE_FILE.equals(normalizedType)) {
            String trimmedObjectId = objectId.trim();
            validateAttachmentOwnership(clerkUserId, trimmedObjectId);
            c.setSourceType(SOURCE_TYPE_FILE);
            c.setAttachmentObjectId(trimmedObjectId);
            c.setAttachmentFilename(truncateToNull(filename, ATTACHMENT_FILENAME_MAX_LENGTH));
            c.setYoutubeUrl(null);
            c.setInputText(null);
            c.setTitle(truncate(filename == null || filename.isBlank() ? DRAFT_TITLE : filename.trim(),
                    TITLE_MAX_LENGTH));
        } else if (SOURCE_TYPE_YOUTUBE.equals(normalizedType)) {
            String url = normalizeYoutubeUrl(rawYoutubeUrl != null ? rawYoutubeUrl : text);
            ensureTextFitsCommandPayload(url, "YouTube 链接");
            c.setSourceType(SOURCE_TYPE_YOUTUBE);
            c.setAttachmentObjectId(null);
            c.setAttachmentFilename(null);
            c.setYoutubeUrl(url);
            c.setInputText(url);
            c.setTitle(YOUTUBE_SOURCE_TITLE);
        } else {
            String trimmed = text.trim();
            ensureTextFitsCommandPayload(trimmed, "粘贴文本");
            c.setSourceType(SOURCE_TYPE_TEXT);
            c.setAttachmentObjectId(null);
            c.setAttachmentFilename(null);
            c.setYoutubeUrl(null);
            c.setInputText(trimmed);
            c.setTitle(truncate(trimmed, TITLE_MAX_LENGTH));
        }
        c.setCourseName(truncateToNull(courseName, COURSE_NAME_MAX_LENGTH));
        c.setLearningGoal(normalizeLearningGoal(learningGoal));
        c.setExamReferencesJson(serializeExamReferences(normalizeExamReferences(clerkUserId, examReferences)));
        c.setOutputLanguage(truncateToNull(outputLanguage, OUTPUT_LANGUAGE_MAX_LENGTH));
        c.setInfographicStyle(normalizeInfographicStyle(infographicStyle));
        c.setFeatures(normalizeNoteFeatures(features));
        validateMessage(query, true);
        return c;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public NoteTurnPreparation saveFirstTurn(String clerkUserId, Long conversationId, NoteConversation input, String query) {
        NoteConversation c = getOwned(clerkUserId, conversationId);
        if (STATUS_GENERATING.equals(c.getStatus()) || INFOGRAPHIC_STATUS_GENERATING.equals(c.getInfographicStatus())) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "正在生成，请稍候");
        }
        c.setSourceType(input.getSourceType());
        c.setAttachmentObjectId(input.getAttachmentObjectId());
        c.setAttachmentFilename(input.getAttachmentFilename());
        c.setYoutubeUrl(input.getYoutubeUrl());
        c.setInputText(input.getInputText());
        c.setTitle(input.getTitle());
        c.setCourseName(input.getCourseName());
        c.setLearningGoal(input.getLearningGoal());
        c.setExamReferencesJson(input.getExamReferencesJson());
        c.setOutputLanguage(input.getOutputLanguage());
        // 空值表示“没改风格”：重新生成时沿用会话已有选择；旧会话/首轮回落 classic。
        String requestedStyle = input.getInfographicStyle();
        c.setInfographicStyle(requestedStyle != null
                ? requestedStyle
                : (c.getInfographicStyle() == null || c.getInfographicStyle().isBlank()
                        ? INFOGRAPHIC_STYLE_CLASSIC : c.getInfographicStyle()));
        // null = 旧客户端（按全部生成）；空列表 = 只生成笔记正文。
        c.setFeatures(input.getFeatures());
        c.setNoteMd(null);
        // 重新生成时先清掉旧 extras：否则导图/博客 tab 会在新结果到达前展示上一版内容
        c.setMindmapJson(null);
        c.setBlogMd(null);
        c.setQuizJson(null);
        c.setQuizAttemptJson(null);
        c.setInfographicUrl(null);
        c.setBlogAudioStatus(null);
        c.setBlogAudioJson(null);
        c.setBlogAudioSourceHash(null);
        // 重新提交素材意味着旧知识图作废；新图由派发器按额度置为 GENERATING / QUOTA_EXHAUSTED。
        c.setInfographicStatus(INFOGRAPHIC_STATUS_NONE);
        // 新一轮生成重新计数：旧版本基线对本次结果不再有意义
        c.setNoteVersion(0L);
        c.setStatus(STATUS_GENERATING);
        repo.saveConversation(c, Change.FIRST_TURN);
        syncMainlineTitle(clerkUserId, c);

        repo.deleteMessages(c.getId());
        String q = blankToNull(query);
        if (q != null) {
            appendMessage(c, NoteMessage.ROLE_USER, NoteMessage.TYPE_TEXT, q);
        }
        return NoteTurnPreparation.builder().conversation(c).history(List.of()).build();
    }

    public String validateMessage(String message, boolean optional) {
        String text = blankToNull(message);
        if (text != null) {
            ensureTextFitsCommandPayload(text, "本轮提问");
        } else if (!optional) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "请输入内容后再发送");
        }
        return text;
    }

    /**
     * 后续轮准备：校验消息 → **先取历史** → 落本轮用户消息 → 置 generating。
     * <p>顺序不能反：history 若在本轮消息落库之后取，会把当前这轮重复喂给模型。
     */
    @Transactional
    public NoteTurnPreparation prepareFollowUpTurn(String clerkUserId, Long conversationId, String message) {
        NoteConversation c = getOwned(clerkUserId, conversationId);
        String text = validateMessage(message, false);
        List<Map<String, Object>> history = buildHistory(c.getId());
        appendMessage(c, NoteMessage.ROLE_USER, NoteMessage.TYPE_TEXT, text);
        c.setStatus(STATUS_GENERATING);
        repo.saveConversation(c, Change.STATUS);
        return NoteTurnPreparation.builder().conversation(c).history(history).build();
    }

    /**
     * 裁剪出下发给 Python 的会话历史（旧→新）。
     * <p>从最近往前累计，命中「条数上限」或「字符预算」即停 —— 保证拿到的是**连续**的最近若干轮。
     */
    public List<Map<String, Object>> buildHistory(Long conversationId) {
        List<NoteMessage> recent = repo.listRecentMessages(conversationId, HISTORY_MAX_MESSAGES);
        List<Map<String, Object>> picked = new ArrayList<>();
        int budget = HISTORY_MAX_CHARS;
        for (int i = recent.size() - 1; i >= 0; i--) {
            NoteMessage m = recent.get(i);
            String content = m.getContentMd() == null ? "" : m.getContentMd();
            if (content.isBlank()) {
                continue;
            }
            if (content.length() > budget) {
                break;
            }
            budget -= content.length();
            picked.add(0, Map.of(
                    "role", normalizeRole(m.getRole()),
                    "content", content));
        }
        return picked;
    }

    private NoteMessage appendMessage(NoteConversation c, String role, String type, String content) {
        NoteMessage m = new NoteMessage();
        m.setConversationId(c.getId());
        m.setRole(role);
        m.setMsgType(type);
        m.setContentMd(content);
        return repo.appendMessage(m);
    }

    /**
     * 解析用户显式引用的历史笔记，供本轮 prompt 作为上下文。
     *
     * <p>三道关：<b>归属</b>（只认 {@code getOwnedConversation}，别人的 id 直接跳过、不泄露存在性）、
     * <b>条数</b>（{@value #REFERENCED_NOTE_MAX_COUNT} 条封顶）、<b>字符</b>（每条
     * {@value #REFERENCED_NOTE_EXCERPT_CHARS}、总量 {@value #REFERENCED_NOTES_TOTAL_CHARS}）。
     * 正文要挤进 MQ payload 的 TEXT 列，不裁会直接撑爆信封。
     */
    public List<Map<String, Object>> resolveReferencedNotes(String clerkUserId, Long currentConversationId,
                                                           List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> notes = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        int budget = REFERENCED_NOTES_TOTAL_CHARS;
        for (Long id : ids) {
            if (id == null || id <= 0) {
                continue;
            }
            if (notes.size() >= REFERENCED_NOTE_MAX_COUNT || budget <= 0) {
                break;
            }
            // 引用自己当前这篇没有意义；重复 id 只算一次
            if (id.equals(currentConversationId) || !seen.add(id)) {
                continue;
            }
            Optional<NoteConversation> found = repo.getOwnedConversation(clerkUserId, id);
            if (found.isEmpty()) {
                continue;
            }
            NoteConversation reference = found.get();
            String md = reference.getNoteMd();
            if (md == null || md.isBlank()) {
                continue;
            }
            int take = Math.min(Math.min(REFERENCED_NOTE_EXCERPT_CHARS, budget), md.length());
            String excerpt = md.substring(0, take);
            budget -= excerpt.length();
            Map<String, Object> note = new LinkedHashMap<>();
            note.put("title", reference.getTitle());
            note.put("excerpt", excerpt);
            if (take < md.length()) {
                note.put("truncated", true);
            }
            notes.add(note);
        }
        return notes;
    }

    private static final int REFERENCED_VIEWS_TOTAL_CHARS = 12_000;
    private static final int REFERENCED_VIEW_MAX_CHARS = 6_000;

    /**
     * 解析当前会话右侧功能引用（{@code note / quiz / mindmap / podcast}）：
     * 从最新会话数据与作答记录组装紧凑上下文并按字符预算裁剪。
     */
    public List<Map<String, Object>> resolveReferencedViews(NoteConversation conv,
                                                            List<String> rawViews,
                                                            String latestNoteMd) {
        if (conv == null || rawViews == null || rawViews.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> views = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        int budget = REFERENCED_VIEWS_TOTAL_CHARS;
        for (String raw : rawViews) {
            if (views.size() >= 5 || budget <= 0) {
                break;
            }
            String key = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
            if (key.isEmpty() || !seen.add(key)) {
                continue;
            }
            String label;
            String rawContent;
            switch (key) {
                case "note" -> {
                    label = "Study Note";
                    rawContent = blankToNull(latestNoteMd) != null ? latestNoteMd : conv.getNoteMd();
                }
                case "guide" -> {
                    label = "Exam Study Guide";
                    rawContent = conv.getStudyGuideMd();
                }
                case "quiz" -> {
                    label = "Mock Quiz & Latest Attempt";
                    rawContent = formatQuizViewContext(conv.getQuizJson(), conv.getQuizAttemptJson());
                }
                case "mindmap" -> {
                    label = "Mind Map Outline";
                    rawContent = formatMindmapOutline(conv.getMindmapJson());
                }
                case "podcast" -> {
                    label = "Podcast Script";
                    rawContent = conv.getBlogMd();
                }
                default -> {
                    continue;
                }
            }
            String trimmed = blankToNull(rawContent);
            if (trimmed == null) {
                continue;
            }
            int cap = Math.min(REFERENCED_VIEW_MAX_CHARS, budget);
            String clipped = trimmed.length() > cap ? trimmed.substring(0, cap) + "\n...(truncated)" : trimmed;
            budget -= Math.min(trimmed.length(), cap);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("view", key);
            item.put("label", label);
            item.put("content", clipped);
            views.add(item);
        }
        return views;
    }

    private String formatQuizViewContext(String rawQuizJson, String rawAttemptJson) {
        List<Map<String, Object>> questions = parseQuizQuestions(rawQuizJson);
        if (questions.isEmpty()) {
            return null;
        }
        Map<String, Object> attempt = null;
        if (rawAttemptJson != null && !rawAttemptJson.isBlank()) {
            try {
                Object parsed = objectMapper.readValue(rawAttemptJson, Object.class);
                if (parsed instanceof Map<?, ?> map) {
                    attempt = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : map.entrySet()) {
                        if (e.getKey() != null) {
                            attempt.put(String.valueOf(e.getKey()), e.getValue());
                        }
                    }
                }
            } catch (JsonProcessingException ignored) {
                attempt = null;
            }
        }
        StringBuilder sb = new StringBuilder();
        Map<?, ?> answers = attempt != null && attempt.get("answers") instanceof Map<?, ?> m ? m : Map.of();
        Map<?, ?> results = attempt != null && attempt.get("results") instanceof Map<?, ?> m ? m : Map.of();
        if (attempt != null) {
            sb.append("Latest Attempt Status: ").append(str(attempt.get("status"))).append('\n');
            if (attempt.get("earnedScore") != null && attempt.get("totalScore") != null) {
                sb.append("Score: ").append(attempt.get("earnedScore"))
                        .append('/').append(attempt.get("totalScore")).append('\n');
            }
            if (attempt.get("correctCount") != null && attempt.get("totalQuestions") != null) {
                sb.append("Correct Count: ").append(attempt.get("correctCount"))
                        .append('/').append(attempt.get("totalQuestions")).append('\n');
            }
            String summary = blankToNull(str(attempt.get("summary")));
            if (summary != null) {
                sb.append("AI Grading Summary: ").append(summary).append('\n');
            }
            sb.append('\n');
        }
        for (int i = 0; i < questions.size(); i++) {
            Map<String, Object> q = questions.get(i);
            String qid = resolveQuizQuestionId(q, i);
            String type = str(q.get("type")).isEmpty() ? "single_choice" : str(q.get("type"));
            Object resObj = results.get(qid);
            Map<?, ?> res = resObj instanceof Map<?, ?> m ? m : null;
            String tag = "UNANSWERED";
            if (res != null) {
                if (Boolean.TRUE.equals(res.get("pending"))) {
                    tag = "PENDING";
                } else if (Boolean.TRUE.equals(res.get("correct"))) {
                    tag = "CORRECT";
                } else {
                    tag = "WRONG";
                }
            }
            sb.append(i + 1).append(". [").append(tag).append("] (").append(type).append(") ")
                    .append(str(q.get("question"))).append('\n');
            if (answers.containsKey(qid)) {
                sb.append("   Student answer: ")
                        .append(formatQuizChoiceValue(answers.get(qid), q.get("options")))
                        .append('\n');
            }
            String ref = blankToNull(str(q.get("referenceAnswer")));
            if (ref == null) {
                ref = blankToNull(str(q.get("answer")));
            }
            if (ref != null) {
                sb.append("   Reference/Answer: ").append(ref).append('\n');
            } else if (q.get("options") instanceof List<?> opts && !opts.isEmpty()) {
                for (int oi = 0; oi < opts.size(); oi++) {
                    char letter = (char) ('A' + oi);
                    sb.append("   ").append(letter).append(". ").append(opts.get(oi)).append('\n');
                }
                if (q.get("answerIndex") != null) {
                    sb.append("   Correct answer: ")
                            .append(formatQuizChoiceValue(q.get("answerIndex"), opts))
                            .append('\n');
                } else if (q.get("answerIndices") != null) {
                    sb.append("   Correct answers: ")
                            .append(formatQuizChoiceValue(q.get("answerIndices"), opts))
                            .append('\n');
                }
            }
            if (res != null && res.get("feedback") != null) {
                String fb = blankToNull(String.valueOf(res.get("feedback")));
                if (fb != null) {
                    sb.append("   Feedback: ").append(fb).append('\n');
                }
            }
        }
        return sb.toString().trim();
    }

    private static String formatQuizChoiceValue(Object value, Object optionsObj) {
        List<?> opts = optionsObj instanceof List<?> list ? list : List.of();
        if (value instanceof Number num) {
            int idx = num.intValue();
            if (idx >= 0 && idx < opts.size()) {
                return ((char) ('A' + idx)) + " (" + opts.get(idx) + ")";
            }
            return String.valueOf(idx);
        }
        if (value instanceof List<?> list) {
            List<String> formatted = new ArrayList<>();
            for (Object item : list) {
                formatted.add(formatQuizChoiceValue(item, opts));
            }
            return String.join(", ", formatted);
        }
        return String.valueOf(value);
    }

    private String formatMindmapOutline(String rawMindmapJson) {
        if (rawMindmapJson == null || rawMindmapJson.isBlank()) {
            return null;
        }
        try {
            Object parsed = objectMapper.readValue(rawMindmapJson, Object.class);
            StringBuilder sb = new StringBuilder();
            appendMindmapNode(parsed, 0, sb);
            return blankToNull(sb.toString());
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static void appendMindmapNode(Object nodeObj, int depth, StringBuilder sb) {
        if (depth > 8 || !(nodeObj instanceof Map<?, ?> node)) {
            return;
        }
        String label = null;
        for (String key : List.of("label", "title", "name", "text", "topic")) {
            Object val = node.get(key);
            if (val != null && !String.valueOf(val).isBlank()) {
                label = String.valueOf(val).trim();
                break;
            }
        }
        if (label != null) {
            sb.append("  ".repeat(depth)).append("- ").append(label).append('\n');
        }
        Object children = node.get("children");
        if (children instanceof List<?> list) {
            for (Object child : list) {
                appendMindmapNode(child, label != null ? depth + 1 : depth, sb);
            }
        }
    }

    private static String normalizeRole(String role) {
        return NoteMessage.ROLE_ASSISTANT.equals(role) ? NoteMessage.ROLE_ASSISTANT : NoteMessage.ROLE_USER;
    }

    // ============ 章节级改动提案（后续轮） ============

    /**
     * 落一份**待确认**提案（{@code NOTE_EDIT_PROPOSAL_READY}）。
     * <p>只写待审列：{@code note_md} 与 {@code note_version} 都**不动** —— 用户在编辑器里
     * 逐块接受/忽略后才由 {@link #commitProposal} 落库。
     * <p>同一会话只保留一份提案（新提案覆盖旧的，记日志）：审到一半基线又被改比丢掉提案更难排查。
     */
    @Transactional
    public void savePendingProposal(Long verlaConversationId, Map<String, Object> proposal) {
        if (proposal == null || proposal.isEmpty() || !proposal.containsKey("changes")) {
            log.warn("[Notes] proposal dropped: empty payload verlaConvId={}", verlaConversationId);
            return;
        }
        String proposalJson;
        try {
            proposalJson = objectMapper.writeValueAsString(proposal);
        } catch (JsonProcessingException e) {
            log.warn("[Notes] proposal dropped: un-serializable payload verlaConvId={}", verlaConversationId);
            return;
        }
        Long baseVersion = asLong(proposal.get("baseVersion"));
        NoteConversation c = repo.findByVerlaConversationId(verlaConversationId).orElse(null);
        if (c == null) {
            // 同 applyGeneratedTitle：提案丢了只是"没得审"，不该把 inbox cursor 卡住
            log.warn("[Notes] proposal dropped: no note conversation linked to verlaConvId={}",
                    verlaConversationId);
            return;
        }
        // 过期提案别再存：事件重放（inbox 重扫 / Python 重投）会把已经提交过的提案再写回来，
        // 前端下次快照又进审阅态，点接受时 baseVersion 对不上 → 永远卡在「待确认」。
        long currentVersion = c.getNoteVersion() == null ? 0L : c.getNoteVersion();
        if (baseVersion != null && baseVersion < currentVersion) {
            log.info("[Notes] stale proposal dropped verlaConvId={} baseVersion={} current={}",
                    verlaConversationId, baseVersion, currentVersion);
            return;
        }
        if (c.getPendingProposalJson() != null && !c.getPendingProposalJson().isBlank()) {
            log.info("[Notes] pending proposal replaced verlaConvId={}", verlaConversationId);
        }
        c.setPendingProposalJson(proposalJson);
        repo.saveConversation(c, Change.PROPOSAL);
        log.info("[Notes] proposal staged verlaConvId={} baseVersion={}", verlaConversationId, baseVersion);
    }

    /**
     * 用户逐块决策后提交：只应用 **accepted** 的 hunk。
     * <ul>
     *   <li>乐观锁：{@code baseVersion} 与库中基线不一致 → 参数错误（前端刷新重审）</li>
     *   <li>全部接受 → 直接用提案里的完整 md（零歧义）；**部分接受** → 逐 hunk 按上下文定位替换</li>
     *   <li>一个都没接受 → 只清空提案，正文与版本都不动</li>
     * </ul>
     */
    @Transactional
    public NoteConversation commitProposal(String clerkUserId, Long conversationId, String proposalId,
                                           Long baseVersion, List<Map<String, Object>> decisions) {
        NoteConversation c = getOwned(clerkUserId, conversationId);
        String raw = c.getPendingProposalJson();
        if (raw == null || raw.isBlank()) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "没有待确认的改动");
        }
        Map<String, Object> proposal = readJson(raw);
        if (proposalId == null || !proposalId.equals(str(proposal.get("proposalId")))) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "改动提案已更新，请刷新后重试");
        }
        long current = c.getNoteVersion() == null ? 0L : c.getNoteVersion();
        if (baseVersion != null && baseVersion != current) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "笔记版本已更新，请刷新后重试");
        }

        Map<String, String> decisionByHunk = new HashMap<>();
        for (Map<String, Object> decision : decisions == null ? List.<Map<String, Object>>of() : decisions) {
            String hunkId = str(decision.get("hunkId"));
            if (!hunkId.isBlank()) {
                decisionByHunk.put(hunkId, str(decision.get("status")).toLowerCase(Locale.ROOT));
            }
        }
        List<Map<String, Object>> changes = asHunkList(proposal.get("changes"));
        List<Map<String, Object>> accepted = changes.stream()
                .filter(hunk -> "accepted".equals(decisionByHunk.get(str(hunk.get("id")))))
                .toList();

        if (accepted.isEmpty()) {
            // 全拒绝：什么都不改，只把待审清掉
            c.setPendingProposalJson(null);
            repo.saveConversation(c, Change.PROPOSAL);
            log.info("[Notes] proposal rejected verlaConvId={} hunks={}",
                    c.getVerlaConversationId(), changes.size());
            return c;
        }

        String nextMd;
        if (accepted.size() == changes.size()) {
            // 全接受：提案里那份完整 md 就是结果，不必逐块重放（避免定位歧义）
            nextMd = str(proposal.get("proposedContentMd"));
            if (nextMd.isBlank()) {
                throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "改动内容为空，请刷新后重试");
            }
        } else {
            nextMd = c.getNoteMd() == null ? "" : c.getNoteMd();
            for (Map<String, Object> hunk : accepted) {
                nextMd = applyHunk(nextMd, hunk);
            }
        }

        c.setNoteMd(nextMd);
        c.setNoteVersion(current + 1);
        c.setPendingProposalJson(null);
        c.setStatus(STATUS_COMPLETED);
        c.setUpdatedAt(LocalDateTime.now());
        repo.saveConversation(c, Change.ACCEPT);
        log.info("[Notes] proposal committed verlaConvId={} accepted={}/{} version={}",
                c.getVerlaConversationId(), accepted.size(), changes.size(), c.getNoteVersion());
        return c;
    }

    /** 快照用：把待审提案解析成结构化数据（无提案返回 null）。 */
    public Map<String, Object> parsePendingProposal(NoteConversation c) {
        String raw = c == null ? null : c.getPendingProposalJson();
        return raw == null || raw.isBlank() ? null : readJson(raw);
    }

    /**
     * 按「prefix + originalText + suffix」定位并替换（没带上下文时只用 originalText）。
     * <p>Python 目前**刻意不带** prefix/suffix —— 前端的改动装饰在"渲染后的显示文本"里定位，
     * 而这里在原始 md 里定位，同一个字段服务两个文本空间必然有一边对不上。所以：
     * <ul>
     *   <li>命中唯一 → 替换；</li>
     *   <li>命中多次（少见，但可能是同一段文本出现两遍）→ 报错，**不赌**第一个；</li>
     *   <li>一次都没命中（用户手改过）→ 报错让前端刷新重审。</li>
     * </ul>
     */
    private static String applyHunk(String md, Map<String, Object> hunk) {
        String original = str(hunk.get("originalText"));
        String proposed = str(hunk.get("proposedText"));
        if (original.isEmpty()) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "改动缺少定位文本，请刷新后重试");
        }
        Map<String, Object> anchor = asMap(hunk.get("anchor"));
        String prefix = str(anchor.get("prefix"));
        String suffix = str(anchor.get("suffix"));

        String needle = prefix + original + suffix;
        int index = (prefix.isEmpty() && suffix.isEmpty()) ? -1 : md.indexOf(needle);
        if (index >= 0 && md.indexOf(needle, index + 1) < 0) {
            return md.substring(0, index) + prefix + proposed + suffix + md.substring(index + needle.length());
        }

        int first = md.indexOf(original);
        if (first >= 0 && md.indexOf(original, first + 1) < 0) {
            return md.substring(0, first) + proposed + md.substring(first + original.length());
        }

        // 编辑器序列化后的 Markdown 与库内原文可能只差空行/列表符号；此时按章节标题
        // 或前言范围重放，避免用户「接受」后却因为定位失败被迫刷新重审。
        String op = str(hunk.get("op"));
        if ("update_section".equals(op)) {
            String replaced = replaceSectionByHeading(
                    md, str(hunk.get("heading")), original, proposed);
            if (replaced != null) {
                return replaced;
            }
        }
        if ("preamble".equals(op)) {
            String replaced = replacePreamble(md, original, proposed);
            if (replaced != null) {
                return replaced;
            }
        }
        throw new BusinessException(ApiCode.PARAM_ERROR.getCode(),
                "笔记内容已变化，无法唯一定位要修改的片段，请刷新后重试");
    }

    /** 按标题替换整节；仅当该节与 original 除空白/列表符号外一致时才视为可安全重放。 */
    private static String replaceSectionByHeading(
            String md, String heading, String original, String proposed) {
        String target = normalizeMarkdownHeading(heading);
        if (target.isEmpty()) {
            return null;
        }
        String[] lines = md.split("\n", -1);
        int start = -1;
        int depth = -1;
        for (int i = 0; i < lines.length; i += 1) {
            var matcher = MARKDOWN_HEADING_PATTERN.matcher(lines[i]);
            if (!matcher.matches()) {
                continue;
            }
            if (start < 0) {
                if (matcher.group(2).strip().equals(target)) {
                    start = i;
                    depth = matcher.group(1).length();
                }
            } else if (matcher.group(1).length() <= depth) {
                return joinWithSection(lines, start, i, original, proposed);
            }
        }
        return start < 0 ? null : joinWithSection(lines, start, lines.length, original, proposed);
    }

    private static String joinWithSection(
            String[] lines, int start, int end, String original, String proposed) {
        String existing = String.join("\n", java.util.Arrays.copyOfRange(lines, start, end));
        if (!normalizeMarkdownForMatch(existing).equals(normalizeMarkdownForMatch(original))) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (int i = 0; i < start; i += 1) {
            out.add(lines[i]);
        }
        out.add(sectionBody(lines[start], proposed));
        // 新章节与下一个标题之间必须留空行：前端 TipTap 的 ordered-list tokenizer
        // 会把紧跟在列表项后的 `## 标题` 吞进列表项，渲染成普通文本。
        if (end < lines.length) {
            out.add("");
        }
        for (int i = end; i < lines.length; i += 1) {
            out.add(lines[i]);
        }
        return String.join("\n", out);
    }

    private static String sectionBody(String headingLine, String proposed) {
        String body = proposed == null ? "" : proposed.strip();
        if (body.isEmpty()) {
            return headingLine;
        }
        return MARKDOWN_HEADING_PATTERN.matcher(body).matches()
                ? body
                : headingLine + "\n\n" + body;
    }

    /** 前言没有固定标题：替换第一个标题之前的全部文本。 */
    private static String replacePreamble(String md, String original, String proposed) {
        String body = proposed == null ? "" : proposed.strip();
        if (body.isEmpty()) {
            return null;
        }
        String[] lines = md.split("\n", -1);
        int firstHeading = lines.length;
        for (int i = 0; i < lines.length; i += 1) {
            if (MARKDOWN_HEADING_PATTERN.matcher(lines[i]).matches()) {
                firstHeading = i;
                break;
            }
        }
        String existing = String.join("\n", java.util.Arrays.copyOfRange(lines, 0, firstHeading));
        if (!normalizeMarkdownForMatch(existing).equals(normalizeMarkdownForMatch(original))) {
            return null;
        }
        List<String> out = new ArrayList<>();
        out.add(body);
        for (int i = firstHeading; i < lines.length; i += 1) {
            out.add(lines[i]);
        }
        return String.join("\n", out);
    }

    private static String normalizeMarkdownHeading(String heading) {
        return heading == null ? "" : heading.replaceFirst("^#{1,6}\\s*", "").strip();
    }

    /** 只抹平空白/列表符号差异；正文有实质改动时仍应失败，避免覆盖用户手改。 */
    private static String normalizeMarkdownForMatch(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String line : text.replace("\r\n", "\n").replace('\r', '\n').split("\n")) {
            String normalized = line.strip().replaceAll("\\s+", " ");
            if (normalized.isEmpty()) {
                continue;
            }
            normalized = normalized.replaceFirst("^[-+*]\\s+", "- ");
            out.append(normalized).append('\n');
        }
        return out.toString().strip();
    }

    private Map<String, Object> readJson(String raw) {
        try {
            return objectMapper.readValue(raw, new TypeReference<Map<String, Object>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to parse note pending proposal", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asHunkList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        return list.stream()
                .filter(Map.class::isInstance)
                .map(item -> (Map<String, Object>) item)
                .toList();
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString();
    }

    private static Long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return null;
        }
        try {
            return Long.valueOf(value.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ============ 用户编辑 / 结果回填 ============

    /**
     * AI 起的会话名（{@code NOTE_TITLE_RESOLVED}）：写 demo 表并同步主线表。
     * <p>两张表必须一起写：工作台左栏读 demo 表、Dashboard 的 AI Note 分区读主线表，
     * 只写一处就会出现「列表里一个名字、工作台里另一个」。
     * <p>只动标题，不碰 status / note_version（起名与生成进度无关）。
     * <p><b>刻意不抛异常</b>（与 {@link #applyArtifactCommit} 相反）：正文丢了是数据事故，
     * 而标题丢了只是不好看 —— handler 抛异常会让该行标 FAILED 且 cursor 不推进，
     * 用一次"好不好看"的失败把整条会话卡住不划算，所以这里降级成可 grep 的 WARN。
     */
    @Transactional
    public void applyGeneratedTitle(Long verlaConversationId, String title) {
        String trimmed = blankToNull(title);
        if (trimmed == null) {
            return;
        }
        NoteConversation c = repo.findByVerlaConversationId(verlaConversationId).orElse(null);
        if (c == null) {
            log.warn("[Notes] title dropped: no note conversation linked to verlaConvId={}",
                    verlaConversationId);
            return;
        }
        String next = truncate(trimmed, TITLE_MAX_LENGTH);
        c.setTitle(next);
        repo.saveConversation(c, Change.TITLE);
        syncMainlineTitle(c.getClerkUserId(), c);
        log.info("[Notes] generated title applied verlaConvId={} title={}", verlaConversationId, next);
    }


    /**
     * 用户重命名笔记标题：demo 表与主线 title 一起改，保证工作台/历史/Dashboard 一致。
     * <p>只改标题，不动正文、版本与状态。
     */
    @Transactional
    public NoteConversation renameTitle(String clerkUserId, Long conversationId, String title) {
        NoteConversation c = getOwned(clerkUserId, conversationId);
        String next = truncateToNull(title, TITLE_MAX_LENGTH);
        if (next == null) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "标题不能为空");
        }
        c.setTitle(next);
        c.setUpdatedAt(LocalDateTime.now());
        repo.saveConversation(c, Change.TITLE);
        syncMainlineTitle(clerkUserId, c);
        return c;
    }

    /**
     * 用户手改保存：以传入 baseVersion 做乐观锁，成功后版本 +1。
     * <p>与 AI 写入（{@link #applyArtifactCommit}）分开：AI 写入不能被记成用户编辑，
     * 用户编辑也不能覆盖 AI 之后的新版本 —— 版本不匹配时让前端重新拉快照再重试。
     */
    @Transactional
    public NoteConversation saveUserNote(String clerkUserId, Long conversationId,
                                         String contentMd, Long baseVersion) {
        NoteConversation c = getOwned(clerkUserId, conversationId);
        if (contentMd == null || contentMd.isBlank()) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "contentMd 不能为空");
        }
        long current = c.getNoteVersion() == null ? 0L : c.getNoteVersion();
        if (baseVersion != null && baseVersion != current) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "笔记版本已更新，请刷新后重试");
        }
        c.setNoteMd(contentMd);
        c.setNoteVersion(current + 1);
        if (!STATUS_COMPLETED.equals(c.getStatus())) {
            c.setStatus(STATUS_COMPLETED);
        }
        // 手改也是「上次编辑」：不刷新 updatedAt 的话顶栏会一直停在首轮生成时间。
        c.setUpdatedAt(LocalDateTime.now());
        return repo.saveConversation(c, Change.NOTE);
    }

    /**
     * 右侧编辑器保存复习大纲（手动/防抖自动保存共用）。
     */
    @Transactional
    public NoteConversation saveUserStudyGuide(String clerkUserId, Long conversationId, String contentMd) {
        NoteConversation c = getOwned(clerkUserId, conversationId);
        if (contentMd == null || contentMd.isBlank()) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "contentMd 不能为空");
        }
        c.setStudyGuideMd(contentMd);
        c.setUpdatedAt(LocalDateTime.now());
        return repo.saveConversation(c, Change.GUIDE);
    }

    /**
     * AI 写入文档（{@code NOTE_ARTIFACT_COMMIT}）：落最新 md 并推进版本。
     * <p><b>版本以库中最新基线为准</b>：Python 回显的 {@code versionNo} 只用于对账日志 ——
     * 用户可能在 AI 回合中途 PATCH 过，若按 Python 的号覆盖会把用户编辑的版本抹掉。
     */
    @Transactional
    public void applyArtifactCommit(Long verlaConversationId, String contentMd, Long reportedVersionNo) {
        NoteConversation c = repo.findByVerlaConversationId(verlaConversationId).orElse(null);
        if (c == null) {
            throw new IllegalStateException(
                    "Notes conversation not linked to verla conversation " + verlaConversationId);
        }
        if (contentMd == null || contentMd.isBlank()) {
            throw new IllegalStateException(
                    "NOTE_ARTIFACT_COMMIT without contentMd, verlaConversationId=" + verlaConversationId);
        }
        long next = (c.getNoteVersion() == null ? 0L : c.getNoteVersion()) + 1;
        c.setNoteMd(contentMd);
        c.setNoteVersion(next);
        c.setUpdatedAt(LocalDateTime.now());
        // 正文就绪不等于回合完成：extras（导图/播客/测验/知识图）还在生成，
        // 此时置 completed 会让前端把“extras 未到”误判成失败。完成态由
        // NOTE_TURN_COMPLETED -> completeTurn 统一收口。
        repo.saveConversation(c, Change.NOTE);
        if (reportedVersionNo != null && reportedVersionNo != next) {
            // 对账：不一致通常意味着用户在 AI 回合中途手改过（AI 与用户各自推进版本）
            log.warn("[Notes] artifact version reconciled verlaConvId={} pyVersion={} dbVersion={}",
                    verlaConversationId, reportedVersionNo, next);
        }
        log.info("[Notes] artifact committed verlaConvId={} version={} chars={}",
                verlaConversationId, next, contentMd.length());
    }

    /**
     * 笔记 extras（{@code NOTE_EXTRAS_COMMIT}）：导图 JSON / 播客 Markdown / 测验 / 知识图。
     * <p>best-effort：extras 只是附加视图，缺任意一项都不影响笔记本身。
     */
    @Transactional
    public NoteConversation applyExtras(Long verlaConversationId, String mindmapJson, String blogMd,
                                        String quizJson, String infographicUrl) {
        return applyExtras(verlaConversationId, mindmapJson, blogMd, quizJson, infographicUrl, null);
    }

    @Transactional
    public NoteConversation applyExtras(Long verlaConversationId, String mindmapJson, String blogMd,
                                        String quizJson, String infographicUrl, String studyGuideMd) {
        NoteConversation c = repo.findByVerlaConversationId(verlaConversationId).orElse(null);
        if (c == null) {
            log.warn("[Notes] extras dropped: no note conversation for verlaConvId={}", verlaConversationId);
            return null;
        }
        boolean changed = false;
        if (studyGuideMd != null && !studyGuideMd.isBlank()) {
            c.setStudyGuideMd(studyGuideMd);
            changed = true;
        }
        if (mindmapJson != null && !mindmapJson.isBlank()) {
            c.setMindmapJson(mindmapJson);
            changed = true;
        }
        if (blogMd != null && !blogMd.isBlank()) {
            String hash = sha256Hex(blogMd);
            boolean sourceChanged = !hash.equals(c.getBlogAudioSourceHash());
            if (sourceChanged) {
                c.setBlogAudioSourceHash(hash);
                c.setBlogAudioJson(null);
            }
            // 内容变了要重做；上次失败/还没开始的也允许重试；READY 且内容没变则保留 manifest。
            if (sourceChanged || !BLOG_AUDIO_READY.equals(c.getBlogAudioStatus())) {
                c.setBlogAudioStatus(BLOG_AUDIO_PROCESSING);
            }
            c.setBlogMd(blogMd);
            changed = true;
        }
        if (quizJson != null && !quizJson.isBlank()) {
            if (!quizJson.equals(c.getQuizJson())) {
                c.setQuizAttemptJson(null);
            }
            c.setQuizJson(quizJson);
            changed = true;
        }
        if (infographicUrl != null && !infographicUrl.isBlank()) {
            c.setInfographicUrl(infographicUrl);
            c.setInfographicStatus(INFOGRAPHIC_STATUS_READY);
            changed = true;
        }
        if (!changed) {
            return c;
        }
        // 音频 reaper 用 updated_at 判断 PROCESSING 是否过旧；extras 是新活动，必须刷新。
        c.setUpdatedAt(LocalDateTime.now());
        repo.saveConversation(c, Change.EXTRAS);
        log.info("[Notes] extras saved verlaConvId={} mindmap={} blogChars={} quizChars={} infographic={} audioStatus={}",
                verlaConversationId, c.getMindmapJson() != null,
                c.getBlogMd() == null ? 0 : c.getBlogMd().length(),
                c.getQuizJson() == null ? 0 : c.getQuizJson().length(),
                c.getInfographicUrl() != null,
                c.getBlogAudioStatus());
        return c;
    }

    /**
     * 追加模拟试卷新题（{@code NOTE_EXTRAS_COMMIT} 带 {@code appendQuiz=true}）：
     * 将新题追加到现有 {@code quizJson.questions} 末尾并分配不冲突的题号，同时保留已有的 {@code quizAttemptJson}。
     */
    @Transactional
    public NoteConversation appendQuizQuestions(Long verlaConversationId, String incomingQuizJson) {
        if (incomingQuizJson == null || incomingQuizJson.isBlank()) {
            return null;
        }
        NoteConversation c = repo.findByVerlaConversationId(verlaConversationId).orElse(null);
        if (c == null) {
            log.warn("[Notes] quiz append dropped: no note conversation for verlaConvId={}", verlaConversationId);
            return null;
        }
        List<Map<String, Object>> existing = new ArrayList<>(parseQuizQuestions(c.getQuizJson()));
        List<Map<String, Object>> incoming = parseQuizQuestions(incomingQuizJson);
        if (incoming.isEmpty()) {
            return c;
        }
        java.util.Set<String> usedIds = new java.util.HashSet<>();
        for (int i = 0; i < existing.size(); i++) {
            Map<String, Object> q = existing.get(i);
            String qid = resolveQuizQuestionId(q, i);
            if (blankToNull(str(q.get("id"))) == null) {
                q.put("id", qid);
            }
            usedIds.add(qid);
        }
        int nextSeq = existing.size() + 1;
        int added = 0;
        for (Map<String, Object> raw : incoming) {
            if (existing.size() >= MAX_QUIZ_QUESTIONS) {
                break;
            }
            Map<String, Object> copy = new LinkedHashMap<>(raw);
            String candidateId = blankToNull(str(copy.get("id")));
            if (candidateId == null || usedIds.contains(candidateId)) {
                while (usedIds.contains("q" + nextSeq)) {
                    nextSeq += 1;
                }
                candidateId = "q" + nextSeq;
                nextSeq += 1;
            }
            copy.put("id", candidateId);
            usedIds.add(candidateId);
            existing.add(copy);
            added += 1;
        }
        if (added == 0) {
            return c;
        }
        c.setQuizJson(writeJson(Map.of("questions", existing), "quiz questions"));
        c.setUpdatedAt(LocalDateTime.now());
        repo.saveConversation(c, Change.QUIZ);
        log.info("[Notes] quiz questions appended verlaConvId={} added={} total={}",
                verlaConversationId, added, existing.size());
        return c;
    }

    // ============ 模拟试卷作答 / 批改 / 重做 ============

    /** 交卷结果：带回落库后的会话以及是否需要派发 Python 异步批改简答题。 */
    public record QuizSubmissionResult(NoteConversation conversation, boolean needsAiGrading, String attemptId) {
    }

    /**
     * 提交模拟试卷作答：客观题（单选/判断/多选/填空）即时判分；
     * 若含非空简答题则先落 status=GRADING 立即返回，再由调用方通过 MQ 主线派发批改。
     */
    @Transactional
    public QuizSubmissionResult submitQuizAttempt(String clerkUserId, Long conversationId,
                                                Map<String, Object> rawAnswers, Integer durationSec) {
        NoteConversation c = getOwned(clerkUserId, conversationId);
        // 显式重做会清空答卷。持锁读取到已有提交时只返回首次结果，不再派发。
        String existingId = extractAttemptId(c.getQuizAttemptJson());
        if (existingId != null) {
            return new QuizSubmissionResult(c, false, existingId);
        }
        List<Map<String, Object>> questions = parseQuizQuestions(c.getQuizJson());
        if (questions.isEmpty()) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "模拟试卷尚未生成");
        }
        Map<String, Object> inputAnswers = rawAnswers == null ? Map.of() : rawAnswers;
        Map<String, Object> savedAnswers = new LinkedHashMap<>();
        Map<String, Object> results = new LinkedHashMap<>();

        int totalScore = 0;
        int earnedScore = 0;
        int correctCount = 0;
        boolean hasPendingShortAnswer = false;

        for (int i = 0; i < questions.size(); i++) {
            Map<String, Object> q = questions.get(i);
            String qId = resolveQuizQuestionId(q, i);
            String type = resolveQuizQuestionType(q);
            int maxScore = resolveQuizQuestionScore(q, type);
            totalScore += maxScore;

            Object submitted = inputAnswers.get(qId);
            Map<String, Object> itemResult = new LinkedHashMap<>();
            itemResult.put("maxScore", maxScore);

            if ("multiple_choice".equals(type)) {
                List<Integer> actual = normalizeIntList(submitted);
                if (submitted != null) {
                    savedAnswers.put(qId, actual);
                }
                List<Integer> expected = normalizeIntList(q.get("answerIndices"));
                boolean correct = !expected.isEmpty() && expected.equals(actual);
                itemResult.put("correct", correct);
                itemResult.put("earnedScore", correct ? maxScore : 0);
                if (correct) {
                    correctCount += 1;
                    earnedScore += maxScore;
                }
            } else if ("fill_blank".equals(type)) {
                String actualText = submitted == null ? "" : String.valueOf(submitted).trim();
                if (submitted != null) {
                    savedAnswers.put(qId, actualText);
                }
                String expectedText = q.get("answer") == null ? "" : String.valueOf(q.get("answer")).trim();
                boolean correct = !expectedText.isEmpty()
                        && actualText.toLowerCase(Locale.ROOT).equals(expectedText.toLowerCase(Locale.ROOT));
                itemResult.put("correct", correct);
                itemResult.put("earnedScore", correct ? maxScore : 0);
                if (correct) {
                    correctCount += 1;
                    earnedScore += maxScore;
                }
            } else if ("short_answer".equals(type)) {
                String actualText = submitted == null ? "" : String.valueOf(submitted).trim();
                if (submitted != null) {
                    savedAnswers.put(qId, actualText);
                }
                if (actualText.isEmpty()) {
                    itemResult.put("correct", false);
                    itemResult.put("pending", false);
                    itemResult.put("earnedScore", 0);
                } else {
                    itemResult.put("pending", true);
                    itemResult.put("earnedScore", 0);
                    hasPendingShortAnswer = true;
                }
            } else {
                // single_choice / true_false
                Integer actualIdx = asInt(submitted);
                if (actualIdx != null) {
                    savedAnswers.put(qId, actualIdx);
                }
                Integer expectedIdx = asInt(q.get("answerIndex"));
                boolean correct = actualIdx != null && expectedIdx != null && actualIdx.equals(expectedIdx);
                itemResult.put("correct", correct);
                itemResult.put("earnedScore", correct ? maxScore : 0);
                if (correct) {
                    correctCount += 1;
                    earnedScore += maxScore;
                }
            }
            results.put(qId, itemResult);
        }

        // 保留调用方传来的其余答案键，满足前后端提交校验契约
        for (Map.Entry<String, Object> entry : inputAnswers.entrySet()) {
            if (entry.getKey() != null && !savedAnswers.containsKey(entry.getKey()) && entry.getValue() != null) {
                savedAnswers.put(entry.getKey(), entry.getValue());
            }
        }

        boolean hasObjectiveMistakes = !hasPendingShortAnswer
                && !savedAnswers.isEmpty()
                && correctCount < questions.size();
        boolean needsAiGrading = hasPendingShortAnswer || hasObjectiveMistakes;

        String attemptId = "att_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String nowIso = java.time.Instant.now().toString();
        Map<String, Object> attempt = new LinkedHashMap<>();
        attempt.put("attemptId", attemptId);
        attempt.put("status", needsAiGrading ? QUIZ_ATTEMPT_STATUS_GRADING : QUIZ_ATTEMPT_STATUS_GRADED);
        attempt.put("submittedAt", nowIso);
        if (!needsAiGrading) {
            attempt.put("gradedAt", nowIso);
        }
        attempt.put("durationSec", durationSec == null ? 0 : Math.max(0, durationSec));
        attempt.put("totalScore", totalScore);
        attempt.put("earnedScore", earnedScore);
        attempt.put("correctCount", correctCount);
        attempt.put("totalQuestions", questions.size());
        attempt.put("answers", savedAnswers);
        attempt.put("results", results);

        String json = writeJson(attempt, "quiz attempt");
        c.setQuizAttemptJson(json);
        c.setUpdatedAt(LocalDateTime.now());
        repo.saveConversation(c, Change.ATTEMPT);
        log.info("[Notes] quiz submitted demoId={} attemptId={} status={} objectiveEarned={}/{}",
                c.getId(), attemptId, attempt.get("status"), earnedScore, totalScore);
        return new QuizSubmissionResult(c, needsAiGrading, attemptId);
    }

    /** 整卷重做：显式清空 quizAttemptJson。 */
    @Transactional
    public NoteConversation clearQuizAttempt(String clerkUserId, Long conversationId) {
        NoteConversation c = getOwned(clerkUserId, conversationId);
        c.setQuizAttemptJson(null);
        c.setUpdatedAt(LocalDateTime.now());
        repo.saveConversation(c, Change.ATTEMPT);
        log.info("[Notes] quiz attempt cleared demoId={}", c.getId());
        return c;
    }

    /**
     * Python 异步批改回写（{@code NOTE_EXTRAS_COMMIT} 带 {@code quizAttemptJson}）：
     * 严格校验 {@code attemptId} 一致，防止旧批改覆盖新一轮提交或已清空的重做状态。
     */
    @Transactional
    public void applyQuizAttemptResult(Long verlaConversationId, String incomingAttemptJson, String incomingAttemptId) {
        if (incomingAttemptJson == null || incomingAttemptJson.isBlank()) {
            return;
        }
        NoteConversation c = repo.findByVerlaConversationId(verlaConversationId).orElse(null);
        if (c == null) {
            log.warn("[Notes] quiz attempt dropped: no note conversation for verlaConvId={}", verlaConversationId);
            return;
        }
        Map<String, Object> current = safeReadJson(c.getQuizAttemptJson());
        if (current == null || !QUIZ_ATTEMPT_STATUS_GRADING.equals(current.get("status"))) {
            return;
        }
        String currentAttemptId = blankToNull(str(current.get("attemptId")));
        String targetAttemptId = extractAttemptId(incomingAttemptJson);
        if (currentAttemptId == null || !currentAttemptId.equals(targetAttemptId)
                || (blankToNull(incomingAttemptId) != null && !currentAttemptId.equals(incomingAttemptId))) {
            log.info("[Notes] stale quiz attempt ignored verlaConvId={} currentAttemptId={} incomingAttemptId={}",
                    verlaConversationId, currentAttemptId, targetAttemptId);
            return;
        }
        c.setQuizAttemptJson(incomingAttemptJson);
        c.setUpdatedAt(LocalDateTime.now());
        repo.saveConversation(c, Change.ATTEMPT);
        log.info("[Notes] quiz attempt graded verlaConvId={} attemptId={}", verlaConversationId, targetAttemptId);
    }

    /**
     * 简答题异步批改失败兜底：仅更新当前匹配的 {@code quizAttemptJson} 为 FAILED，
     * 保留已判好的客观题结果，绝不改动主会话状态或知识图状态。
     */
    @Transactional
    public void markQuizAttemptFailed(Long verlaConversationId, String incomingAttemptId, String reason) {
        NoteConversation c = repo.findByVerlaConversationId(verlaConversationId).orElse(null);
        if (c == null || c.getQuizAttemptJson() == null || c.getQuizAttemptJson().isBlank()) {
            return;
        }
        Map<String, Object> attempt = safeReadJson(c.getQuizAttemptJson());
        if (attempt == null) {
            return;
        }
        String currentAttemptId = blankToNull(str(attempt.get("attemptId")));
        String targetAttemptId = blankToNull(incomingAttemptId);
        if (!QUIZ_ATTEMPT_STATUS_GRADING.equals(attempt.get("status"))
                || currentAttemptId == null || !currentAttemptId.equals(targetAttemptId)) {
            log.info("[Notes] stale quiz attempt failure ignored verlaConvId={} currentAttemptId={} incomingAttemptId={}",
                    verlaConversationId, currentAttemptId, targetAttemptId);
            return;
        }
        attempt.put("status", QUIZ_ATTEMPT_STATUS_FAILED);
        String msg = blankToNull(reason);
        attempt.put("summary", msg != null ? msg : "Short-answer grading failed. Objective answers remain saved.");
        Map<String, Object> results = asMap(attempt.get("results"));
        if (!results.isEmpty()) {
            Map<String, Object> updatedResults = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : results.entrySet()) {
                if (entry.getValue() instanceof Map<?, ?> rawItem) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> kv : rawItem.entrySet()) {
                        if (kv.getKey() != null) {
                            item.put(String.valueOf(kv.getKey()), kv.getValue());
                        }
                    }
                    if (Boolean.TRUE.equals(item.get("pending"))) {
                        item.put("pending", false);
                        if (blankToNull(str(item.get("feedback"))) == null) {
                            item.put("feedback", "Automatic grading was unavailable for this answer.");
                        }
                    }
                    updatedResults.put(entry.getKey(), item);
                } else {
                    updatedResults.put(entry.getKey(), entry.getValue());
                }
            }
            attempt.put("results", updatedResults);
        }
        c.setQuizAttemptJson(writeJson(attempt, "quiz attempt failure"));
        c.setUpdatedAt(LocalDateTime.now());
        repo.saveConversation(c, Change.ATTEMPT);
        log.warn("[Notes] quiz attempt marked FAILED verlaConvId={} attemptId={} reason={}",
                verlaConversationId, currentAttemptId, reason);
    }

    /** 只读解析会话的备考专项参考，供 MQ 派发器透传给 Python。 */
    public Map<String, Object> parseExamReferences(NoteConversation c) {
        if (c == null || c.getExamReferencesJson() == null || c.getExamReferencesJson().isBlank()) {
            return null;
        }
        Map<String, Object> parsed = safeReadJson(c.getExamReferencesJson());
        return parsed == null || parsed.isEmpty() ? null : parsed;
    }

    private String extractAttemptId(String rawAttemptJson) {
        if (rawAttemptJson == null || rawAttemptJson.isBlank()) {
            return null;
        }
        Map<String, Object> parsed = safeReadJson(rawAttemptJson);
        return parsed == null ? null : blankToNull(str(parsed.get("attemptId")));
    }

    private Map<String, Object> safeReadJson(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return objectMapper.readValue(raw, new TypeReference<Map<String, Object>>() {});
        } catch (JsonProcessingException e) {
            log.warn("[Notes] failed to parse json: {}", e.getMessage());
            return null;
        }
    }

    private String writeJson(Object value, String label) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize " + label, e);
        }
    }

    private List<Map<String, Object>> parseQuizQuestions(String rawQuizJson) {
        if (rawQuizJson == null || rawQuizJson.isBlank()) {
            return List.of();
        }
        try {
            Object parsed = objectMapper.readValue(rawQuizJson, Object.class);
            List<?> rawList = null;
            if (parsed instanceof List<?> list) {
                rawList = list;
            } else if (parsed instanceof Map<?, ?> map && map.get("questions") instanceof List<?> list) {
                rawList = list;
            }
            if (rawList == null) {
                return List.of();
            }
            List<Map<String, Object>> valid = new ArrayList<>();
            for (Object item : rawList) {
                if (!(item instanceof Map<?, ?> rawMap)) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : rawMap.entrySet()) {
                    if (e.getKey() != null) {
                        row.put(String.valueOf(e.getKey()), e.getValue());
                    }
                }
                if (blankToNull(str(row.get("question"))) == null) {
                    continue;
                }
                valid.add(row);
                if (valid.size() >= MAX_QUIZ_QUESTIONS) {
                    break;
                }
            }
            return valid;
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    private static String resolveQuizQuestionId(Map<String, Object> q, int index) {
        String id = blankToNull(str(q.get("id")));
        return id != null ? id : "q" + (index + 1);
    }

    private static String resolveQuizQuestionType(Map<String, Object> q) {
        String raw = str(q.get("type")).trim().toLowerCase(Locale.ROOT);
        if (Set.of("single_choice", "true_false", "multiple_choice", "fill_blank", "short_answer").contains(raw)) {
            return raw;
        }
        if (q.get("answerIndices") instanceof List<?>) {
            return "multiple_choice";
        }
        if (q.get("referenceAnswer") instanceof String && !(q.get("options") instanceof List<?>)) {
            return "short_answer";
        }
        if (q.get("options") instanceof List<?> opts && opts.size() == 2) {
            return "true_false";
        }
        return "single_choice";
    }

    private static int resolveQuizQuestionScore(Map<String, Object> q, String type) {
        Integer raw = asInt(q.get("score"));
        if (raw != null && raw > 0 && raw <= 100) {
            return raw;
        }
        return switch (type) {
            case "true_false" -> 6;
            case "multiple_choice" -> 9;
            case "fill_blank" -> 10;
            case "short_answer" -> 15;
            default -> 8;
        };
    }

    private static Integer asInt(Object value) {
        if (value instanceof Number n) {
            double d = n.doubleValue();
            if (d == Math.rint(d)) {
                return n.intValue();
            }
            return null;
        }
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static List<Integer> normalizeIntList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        java.util.TreeSet<Integer> sorted = new java.util.TreeSet<>();
        for (Object item : list) {
            Integer idx = asInt(item);
            if (idx != null && idx >= 0) {
                sorted.add(idx);
            }
        }
        return new ArrayList<>(sorted);
    }

    /** 轻量代理 YouTube 免费 oEmbed，返回视频标题/作者/缩略图供前端表单即时预览。 */
    public Map<String, Object> fetchYoutubePreview(String rawUrl) {
        requireYoutubeUrl(rawUrl);
        String normalized = normalizeYoutubeUrl(rawUrl);
        java.util.regex.Matcher matcher = YOUTUBE_URL_PATTERN.matcher(normalized);
        String videoId = matcher.matches() ? matcher.group(1) : "";
        String watchUrl = "https://www.youtube.com/watch?v=" + videoId;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("videoId", videoId);
        result.put("url", watchUrl);
        result.put("thumbnailUrl", "https://i.ytimg.com/vi/" + videoId + "/hqdefault.jpg");
        try {
            String encoded = java.net.URLEncoder.encode(watchUrl, StandardCharsets.UTF_8);
            java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(5))
                    .build();
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create("https://www.youtube.com/oembed?format=json&url=" + encoded))
                    .timeout(java.time.Duration.ofSeconds(6))
                    .GET()
                    .build();
            java.net.http.HttpResponse<String> resp = client.send(
                    req, java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 200 && resp.statusCode() < 300 && resp.body() != null && !resp.body().isBlank()) {
                Map<String, Object> body = readJson(resp.body());
                if (body != null) {
                    if (body.get("title") != null) {
                        result.put("title", String.valueOf(body.get("title")).trim());
                    }
                    if (body.get("author_name") != null) {
                        result.put("authorName", String.valueOf(body.get("author_name")).trim());
                    }
                    if (body.get("thumbnail_url") != null) {
                        result.put("thumbnailUrl", String.valueOf(body.get("thumbnail_url")).trim());
                    }
                }
            }
        } catch (Exception ex) {
            log.info("[Notes] YouTube oEmbed preview fallback videoId={}: {}", videoId, ex.getMessage());
        }
        return result;
    }

    /** 只读：事件处理器按主线 id 反查笔记会话（知识图状态/退款判断用）。 */
    public NoteConversation findByVerlaConversationId(Long verlaConversationId) {
        return repo.findByVerlaConversationId(verlaConversationId).orElse(null);
    }

    /**
     * 知识图独立状态（{@code NOTE_INFOGRAPHIC_STATUS}）。
     * <p>URL 到达即视为 READY；否则按 Python 上报状态落库。旧 Python 只发
     * {@code NOTE_EXTRAS_COMMIT} 时由 {@link #applyExtras} 兼容置 READY。
     */
    @Transactional
    public NoteConversation applyInfographicStatus(Long verlaConversationId, String status, String url) {
        NoteConversation c = repo.findByVerlaConversationId(verlaConversationId).orElse(null);
        if (c == null) {
            log.warn("[Notes] infographic status dropped: no note conversation for verlaConvId={}",
                    verlaConversationId);
            return null;
        }
        if (url != null && !url.isBlank()) {
            c.setInfographicUrl(url);
            c.setInfographicStatus(INFOGRAPHIC_STATUS_READY);
        } else {
            c.setInfographicStatus(normalizeInfographicStatus(status));
        }
        c.setUpdatedAt(LocalDateTime.now());
        repo.saveConversation(c, Change.INFOGRAPHIC);
        log.info("[Notes] infographic status verlaConvId={} status={} url={}",
                verlaConversationId, c.getInfographicStatus(), c.getInfographicUrl() != null);
        return c;
    }

    private static String normalizeInfographicStatus(String raw) {
        String normalized = raw == null ? "" : raw.trim().toUpperCase(java.util.Locale.ROOT);
        return INFOGRAPHIC_STATUSES.contains(normalized) ? normalized : INFOGRAPHIC_STATUS_NONE;
    }

    /** 异步预生成完成：只有 blog 内容仍是任务输入的那一份才落 manifest（防止旧任务覆盖新内容）。 */
    @Transactional
    public void markBlogAudioReady(Long conversationId, String sourceHash, String manifestJson) {
        NoteConversation c = repo.findById(conversationId).orElse(null);
        if (c == null) {
            return;
        }
        if (sourceHash == null || !sourceHash.equals(c.getBlogAudioSourceHash())) {
            log.info("[Notes] stale blog audio dropped demoId={}", conversationId);
            return;
        }
        c.setBlogAudioStatus(BLOG_AUDIO_READY);
        c.setBlogAudioJson(manifestJson);
        repo.saveConversation(c, Change.AUDIO);
    }

    /**
     * 回收长时间停在 PROCESSING 的音频任务（进程重启会丢内存队列）。
     * <p>置 FAILED 而不是重新入队：多副本各自重启时避免重复合成；前端会回退按需 TTS。
     */
    @Transactional
    public int failStaleBlogAudio(int staleMinutes) {
        int minutes = Math.max(1, staleMinutes);
        return repo.failStaleBlogAudio(LocalDateTime.now().minusMinutes(minutes));
    }

    /** 预生成失败：保留 blog_md，前端可回退到按需 /blog/tts。 */
    @Transactional
    public void markBlogAudioFailed(Long conversationId, String sourceHash, String reason) {
        NoteConversation c = repo.findById(conversationId).orElse(null);
        if (c == null) {
            return;
        }
        if (sourceHash != null && !sourceHash.equals(c.getBlogAudioSourceHash())) {
            return;
        }
        c.setBlogAudioStatus(BLOG_AUDIO_FAILED);
        c.setBlogAudioJson(null);
        repo.saveConversation(c, Change.AUDIO);
        log.warn("[Notes] blog audio FAILED demoId={} reason={}", conversationId, reason);
    }

    private static String sha256Hex(String text) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(
                    digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("sha-256 unavailable", e);
        }
    }

    /**
     * 回合终态（{@code NOTE_TURN_COMPLETED}）：追加助手消息并把会话置为 completed。
     * <p>没有助手文本时不追加空气泡（例如弱模型「只调工具不说话」）。
     */
    @Transactional
    public void completeTurn(Long verlaConversationId, String assistantText) {
        NoteConversation c = repo.findByVerlaConversationId(verlaConversationId).orElse(null);
        if (c == null) {
            throw new IllegalStateException(
                    "Notes conversation not linked to verla conversation " + verlaConversationId);
        }
        String text = assistantText == null ? "" : assistantText.trim();
        if (!text.isEmpty()) {
            appendMessage(c, NoteMessage.ROLE_ASSISTANT, NoteMessage.TYPE_TEXT, text);
        }
        // Python 没发独立图片状态时的兜底：回合已收口（extras 已 await），
        // 仍在 GENERATING 且没有 URL 说明图片没有交付。
        if (INFOGRAPHIC_STATUS_GENERATING.equals(c.getInfographicStatus())
                && (c.getInfographicUrl() == null || c.getInfographicUrl().isBlank())) {
            c.setInfographicStatus(INFOGRAPHIC_STATUS_FAILED);
        }
        c.setStatus(STATUS_COMPLETED);
        repo.saveConversation(c, Change.FINISH);
        Map<String, Object> props = new HashMap<>();
        props.put("note_version", c.getNoteVersion());
        props.put("note_chars", c.getNoteMd() == null ? 0 : c.getNoteMd().length());
        props.put("has_mindmap", c.getMindmapJson() != null);
        props.put("has_podcast", c.getBlogMd() != null);
        props.put("has_quiz", c.getQuizJson() != null);
        props.put("has_infographic", c.getInfographicUrl() != null);
        props.put("has_study_guide", c.getStudyGuideMd() != null && !c.getStudyGuideMd().isBlank());
        props.put("blog_audio_status", c.getBlogAudioStatus());
        captureNoteAnalytics(c, AnalyticsEvents.NOTE_GENERATION_COMPLETED, props);
    }

    /** 补图未投递时只结束待生成的图片，不改变正文或已交付的图片。 */
    @Transactional
    public void markUndeliveredInfographic(Long verlaConversationId) {
        NoteConversation c = repo.findByVerlaConversationId(verlaConversationId).orElse(null);
        if (c != null && INFOGRAPHIC_STATUS_GENERATING.equals(c.getInfographicStatus())
                && (c.getInfographicUrl() == null || c.getInfographicUrl().isBlank())) {
            c.setInfographicStatus(INFOGRAPHIC_STATUS_FAILED);
            repo.saveConversation(c, Change.INFOGRAPHIC_STATUS);
        }
    }

    /** 失败态是 best-effort：只影响前端提示，不阻塞事件 drain。 */
    @Transactional
    public void markFailed(Long verlaConversationId) {
        markFailed(verlaConversationId, "failed");
    }

    @Transactional
    public void markFailed(Long verlaConversationId, String reason) {
        repo.findByVerlaConversationId(verlaConversationId).ifPresent(c -> {
            boolean firstFailure = !STATUS_FAILED.equals(c.getStatus());
            c.setStatus(STATUS_FAILED);
            if (INFOGRAPHIC_STATUS_GENERATING.equals(c.getInfographicStatus())
                    && (c.getInfographicUrl() == null || c.getInfographicUrl().isBlank())) {
                c.setInfographicStatus(INFOGRAPHIC_STATUS_FAILED);
            }
            repo.saveConversation(c, Change.FINISH);
            if (firstFailure) {
                Map<String, Object> props = new HashMap<>();
                props.put("note_version", c.getNoteVersion());
                props.put("note_chars", c.getNoteMd() == null ? 0 : c.getNoteMd().length());
                props.put("reason", truncate(reason == null ? "failed" : reason, 200));
                captureNoteAnalytics(c, AnalyticsEvents.NOTE_GENERATION_FAILED, props);
            }
        });
    }

    private void captureNoteAnalytics(NoteConversation c, String event, Map<String, Object> props) {
        boolean isExamPrep = c.getFeatures() != null
                && c.getFeatures().toLowerCase(java.util.Locale.ROOT).contains("exam_prep");
        String resolvedEvent = event;
        if (isExamPrep) {
            if (AnalyticsEvents.NOTE_GENERATION_COMPLETED.equals(event)) {
                resolvedEvent = AnalyticsEvents.EXAM_PREP_GENERATION_COMPLETED;
            } else if (AnalyticsEvents.NOTE_GENERATION_FAILED.equals(event)) {
                resolvedEvent = AnalyticsEvents.EXAM_PREP_GENERATION_FAILED;
            } else if (AnalyticsEvents.NOTE_GENERATION_STARTED.equals(event)) {
                resolvedEvent = AnalyticsEvents.EXAM_PREP_GENERATION_STARTED;
            }
        }
        Map<String, Object> properties = new HashMap<>(props);
        properties.put("task_type", isExamPrep ? "exam_prep" : "note");
        properties.put("conversation_id", c.getVerlaConversationId());
        properties.put("note_conversation_id", c.getId());
        analyticsService.capture(c.getClerkUserId(), resolvedEvent, properties);
    }

    // ============ helpers ============

    /**
     * 把 demo 侧的标题（文件名 / 粘贴文本）同步到**主线会话**。
     * <p>Dashboard 的「AI Note」分区与 Recent 卡片读的是 {@code verla_conversations.title}
     * （走 {@code /v1/verla/conversations?segment=note}），而它只在建会话时写过一次
     * 「未命名笔记」—— 不同步的话列表里永远是「未命名笔记」，尽管工作台左栏
     * （读 demo 表）显示的是文件名。
     * <p>best-effort：标题只是展示信息，同步失败不该让整轮生成失败。
     */
    private void syncMainlineTitle(String clerkUserId, NoteConversation c) {
        Long verlaConversationId = c.getVerlaConversationId();
        String title = blankToNull(c.getTitle());
        // 还是草稿占位标题就没必要写（没提交过素材的会话本来就该叫未命名笔记）
        if (verlaConversationId == null || title == null || DRAFT_TITLE.equals(title)) {
            return;
        }
        try {
            verlaConversationService.rename(clerkUserId, verlaConversationId, title);
        } catch (RuntimeException ex) {
            log.warn("[Notes] 主线标题同步失败 verlaConvId={} title={} reason={}",
                    verlaConversationId, title, ex.getMessage());
        }
    }

    private static String normalizeSourceType(String sourceType, String objectId, String text, String youtubeUrl) {
        String raw = sourceType == null ? "" : sourceType.trim().toLowerCase();
        String ytCandidate = blankToNull(youtubeUrl) != null ? youtubeUrl : text;
        if (SOURCE_TYPE_FILE_YOUTUBE.equals(raw)) {
            requireFileObjectId(objectId);
            requireYoutubeUrl(youtubeUrl);
            return SOURCE_TYPE_FILE_YOUTUBE;
        }
        if (SOURCE_TYPE_FILE.equals(raw)) {
            requireFileObjectId(objectId);
            return SOURCE_TYPE_FILE;
        }
        if (SOURCE_TYPE_TEXT.equals(raw)) {
            requireText(text);
            return SOURCE_TYPE_TEXT;
        }
        if (SOURCE_TYPE_YOUTUBE.equals(raw)) {
            requireYoutubeUrl(ytCandidate);
            return SOURCE_TYPE_YOUTUBE;
        }
        if (raw.isEmpty()) {
            boolean hasFile = objectId != null && !objectId.isBlank();
            boolean hasYoutube = youtubeUrl != null && !youtubeUrl.isBlank();
            if (hasFile && hasYoutube) {
                requireYoutubeUrl(youtubeUrl);
                return SOURCE_TYPE_FILE_YOUTUBE;
            }
            if (hasFile) {
                return SOURCE_TYPE_FILE;
            }
            if (hasYoutube) {
                requireYoutubeUrl(youtubeUrl);
                return SOURCE_TYPE_YOUTUBE;
            }
            requireText(text);
            return SOURCE_TYPE_TEXT;
        }
        throw new BusinessException(ApiCode.PARAM_ERROR.getCode(),
                "sourceType 只支持 file、text、youtube 或 file_youtube");
    }

    private void validateAttachmentOwnership(String clerkUserId, String objectId) {
        if (attachmentRepository == null || objectId == null || objectId.isBlank()) {
            return;
        }
        VerlaAttachment att = attachmentRepository.findByObjectId(objectId);
        if (att == null || att.getDeletedAt() != null) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "附件不存在或已被删除: " + objectId);
        }
        if (!clerkUserId.equals(att.getUserId())) {
            throw new BusinessException(ApiCode.NO_PERMISSION.getCode(), "无权使用该附件");
        }
    }

    private Map<String, Object> normalizeExamReferences(String clerkUserId, Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        for (String key : EXAM_REFERENCE_KEYS) {
            Object rawItem = raw.get(key);
            if (!(rawItem instanceof Map<?, ?> itemMap)) {
                continue;
            }
            String objectId = truncateToNull(str(itemMap.get("objectId")), 128);
            String filename = truncateToNull(str(itemMap.get("filename")), EXAM_REFERENCE_FILENAME_MAX_CHARS);
            String text = truncateToNull(str(itemMap.get("text")), EXAM_REFERENCE_TEXT_MAX_CHARS);
            if (objectId != null) {
                validateAttachmentOwnership(clerkUserId, objectId);
            }
            if (objectId == null && text == null) {
                continue;
            }
            Map<String, Object> cleaned = new LinkedHashMap<>();
            if (objectId != null) {
                cleaned.put("objectId", objectId);
            }
            if (filename != null) {
                cleaned.put("filename", filename);
            }
            if (text != null) {
                cleaned.put("text", text);
            }
            normalized.put(key, cleaned);
        }
        return normalized.isEmpty() ? null : normalized;
    }

    private String serializeExamReferences(Map<String, Object> normalized) {
        if (normalized == null || normalized.isEmpty()) {
            return null;
        }
        return writeJson(normalized, "exam references");
    }

    private static void requireFileObjectId(String objectId) {
        if (objectId == null || objectId.isBlank()) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "选择文件上传时必须提供 objectId");
        }
    }

    private static String normalizeYoutubeUrl(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (!trimmed.regionMatches(true, 0, "http://", 0, 7)
                && !trimmed.regionMatches(true, 0, "https://", 0, 8)) {
            return "https://" + trimmed;
        }
        return trimmed;
    }

    private static void requireYoutubeUrl(String text) {
        if (text == null || text.isBlank()) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "必须提供 YouTube 链接");
        }
        if (!YOUTUBE_URL_PATTERN.matcher(normalizeYoutubeUrl(text)).matches()) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "YouTube 链接无效");
        }
    }

    private static void requireText(String text) {
        if (text == null || text.isBlank()) {
            throw new BusinessException(ApiCode.PARAM_ERROR.getCode(), "必须上传文件或粘贴文本");
        }
    }

    private static void ensureTextFitsCommandPayload(String text, String label) {
        int bytes = text.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_INPUT_TEXT_BYTES) {
            throw new BusinessException(
                    ApiCode.PARAM_ERROR.getCode(),
                    label + "过长（" + bytes + " 字节，上限 " + MAX_INPUT_TEXT_BYTES + "），请精简后重试");
        }
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 空值给默认目标；其余按用户原文保存（兼容旧枚举码），超长截断。 */
    private static String normalizeLearningGoal(String raw) {
        String value = blankToNull(raw);
        if (value == null) {
            return LEARNING_GOAL_DEFAULT;
        }
        if (value.length() <= LEARNING_GOAL_MAX_CHARS) {
            return value;
        }
        log.warn("[Notes] learningGoal too long ({} chars) → truncate", value.length());
        return value.substring(0, LEARNING_GOAL_MAX_CHARS);
    }

    /** 空值返回 null（保留「全部生成」语义）；空列表落空串（只生成笔记）。 */
    private static String normalizeNoteFeatures(List<String> raw) {
        if (raw == null) {
            return null;
        }
        LinkedHashSet<String> selected = new LinkedHashSet<>();
        for (String item : raw) {
            String normalized = blankToNull(item);
            if (normalized == null) {
                continue;
            }
            String code = normalized.toLowerCase(Locale.ROOT);
            if (NOTE_FEATURES.contains(code)) {
                selected.add(code);
            } else {
                log.warn("[Notes] unknown feature={} ignored", item);
            }
        }
        return String.join(",", selected);
    }

    /** 空值返回 null（保留会话已有风格）；未知值回落 classic。 */
    private static String normalizeInfographicStyle(String raw) {
        String value = blankToNull(raw);
        if (value == null) {
            return null;
        }
        String normalized = value.toLowerCase(Locale.ROOT);
        if (INFOGRAPHIC_STYLES.contains(normalized)) {
            return normalized;
        }
        log.warn("[Notes] unknown infographicStyle={} → 回落 classic", raw);
        return INFOGRAPHIC_STYLE_CLASSIC;
    }

    private static String truncate(String value, int maxLength) {
        if (value == null) {
            return "";
        }
        return value.length() > maxLength ? value.substring(0, maxLength) : value;
    }

    /** 截断且空值保持 null（标题用 truncate 的 "" 语义，可选字段用这个）。 */
    private static String truncateToNull(String value, int maxLength) {
        String trimmed = blankToNull(value);
        if (trimmed == null) {
            return null;
        }
        return trimmed.length() > maxLength ? trimmed.substring(0, maxLength) : trimmed;
    }
}
