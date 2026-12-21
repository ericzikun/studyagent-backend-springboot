package com.studyagent.api.dto.demo.note;

import com.studyagent.service.application.demo.note.NoteBlogTtsService;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.studyagent.api.dto.verla.support.VerlaPublicIdVoSupport;
import com.studyagent.common.datetime.UtcLocalDateTimeSerializer;
import com.studyagent.service.domain.demo.note.NoteConversation;
import com.studyagent.service.domain.demo.note.NoteMessage;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 笔记会话响应体。
 * <p>{@code id} 是 demo 自己的主键（前端 REST 路径继续用它），
 * {@code verlaConversationId} 是主线 public id（{@code vc_xxx}），用于建立 SSE 事件通道。
 * 刷新页面时 {@code noteMd} 就是已生成的笔记正文（未生成为 null），
 * {@code messages} 是对话栏的消息列表（旧→新）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class NoteConversationVO {

    private Long id;
    private String verlaConversationId;
    private String title;
    private String sourceType;
    private String attachmentObjectId;
    /**
     * 上传附件的原始文件名（标题会被 AI 起的会话名覆盖，所以单独回传）。
     * <p>左栏首页的「提交摘要」气泡靠它渲染带类型图标的文件 chip。
     */
    private String attachmentFilename;
    /** YouTube 视频链接（单独视频或 file_youtube 双来源时有值）。 */
    private String youtubeUrl;
    /**
     * sourceType=text 时粘贴的原始文本。
     * <p>刻意不截断：前端按行数折叠展示，截断会破坏「看全文」。
     */
    private String inputText;
    /** 表单：课程名称。 */
    private String courseName;
    /** 表单：学习目标枚举码。 */
    private String learningGoal;
    /** 备考四类专项参考 JSON（sample/syllabus/weakness/rubric）。 */
    private String examReferencesJson;
    /** 表单：笔记输出语言码。 */
    private String outputLanguage;
    private String noteMd;
    /**
     * 笔记版本号：前端保存时回传作为乐观锁基线（不匹配则 400，需重新拉快照）。
     */
    private Long noteVersion;
    private String status;
    /**
     * 对话栏消息（旧→新）。快照端点返回；派发/保存等端点不查消息表，故为 null。
     */
    private List<NoteMessageVO> messages;
    /**
     * 待用户接受/忽略的章节级改动提案；无待审为 null。
     * <p>落库而不是只放前端内存，刷新页面仍能继续审阅。
     */
    private Map<String, Object> pendingProposal;
    /** 思维导图 JSON 原文（前端解析渲染）；旧会话为 null。 */
    private String mindmapJson;
    /** 博客 Markdown；旧会话为 null。 */
    private String blogMd;
    /** 备考复习大纲 Markdown；旧会话为 null。 */
    private String studyGuideMd;
    /** 四选一测验 JSON；旧会话为 null。 */
    private String quizJson;
    /** 模拟试卷最新作答与批改 JSON；未作答或已重做为 null。 */
    private String quizAttemptJson;
    /** 知识图 OSS URL；旧会话为 null。 */
    private String infographicUrl;
    /** 知识图状态：NONE / GENERATING / READY / FAILED / QUOTA_EXHAUSTED。 */
    private String infographicStatus;
    /** 知识图风格：classic / game_hud / hand_comic / mii_3d；旧会话返回 classic。 */
    private String infographicStyle;
    /**
     * 首轮勾选的扩展功能（mindmap/podcast/quiz/infographic）。
     * <p>null = 旧会话（按全部处理）；空数组 = 只生成笔记。
     */
    private List<String> features;
    /** 播客音频预生成状态：PROCESSING / READY / FAILED；无博客为 null。 */
    private String blogAudioStatus;
    /** 播客音频 manifest JSON（分段 URL/时长/sourceHash）；READY 时有值。 */
    private String blogAudioJson;
    @JsonSerialize(using = UtcLocalDateTimeSerializer.class)
    private LocalDateTime createdAt;
    @JsonSerialize(using = UtcLocalDateTimeSerializer.class)
    private LocalDateTime updatedAt;

    public static NoteConversationVO from(NoteBlogTtsService audio, NoteConversation c) {
        return from(audio, c, null, null);
    }

    public static NoteConversationVO from(NoteBlogTtsService audio, NoteConversation c, List<NoteMessage> messages,
                                          Map<String, Object> pendingProposal) {
        if (c == null) {
            return null;
        }
        return NoteConversationVO.builder()
                .id(c.getId())
                .verlaConversationId(VerlaPublicIdVoSupport.conversation(c.getVerlaConversationId(), true))
                .title(c.getTitle())
                .sourceType(c.getSourceType())
                .attachmentObjectId(c.getAttachmentObjectId())
                .attachmentFilename(c.getAttachmentFilename())
                .youtubeUrl(c.getYoutubeUrl())
                .inputText(c.getInputText())
                .courseName(c.getCourseName())
                .learningGoal(c.getLearningGoal())
                .examReferencesJson(c.getExamReferencesJson())
                .outputLanguage(c.getOutputLanguage())
                .noteMd(c.getNoteMd())
                .noteVersion(c.getNoteVersion())
                .status(c.getStatus())
                .messages(messages == null ? null : messages.stream().map(NoteMessageVO::from).toList())
                .pendingProposal(pendingProposal)
                .mindmapJson(c.getMindmapJson())
                .blogMd(c.getBlogMd())
                .studyGuideMd(c.getStudyGuideMd())
                .quizJson(c.getQuizJson())
                .quizAttemptJson(c.getQuizAttemptJson())
                .infographicUrl(c.getInfographicUrl())
                .infographicStatus(c.getInfographicStatus() == null || c.getInfographicStatus().isBlank()
                        ? "NONE" : c.getInfographicStatus())
                .infographicStyle(c.getInfographicStyle() == null || c.getInfographicStyle().isBlank()
                        ? "classic" : c.getInfographicStyle())
                .features(splitFeatures(c.getFeatures()))
                .blogAudioStatus(c.getBlogAudioStatus())
                .blogAudioJson(c.getBlogAudioJson() == null ? null : audio.playbackManifest(c.getId(), c.getBlogAudioJson()))
                .createdAt(c.getCreatedAt())
                .updatedAt(c.getUpdatedAt())
                .build();
    }

    /** null 原样保留（旧会话=全部）；空串切成空数组（只生成笔记）。 */
    private static List<String> splitFeatures(String features) {
        if (features == null) {
            return null;
        }
        if (features.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(features.split(","))
                .map(String::trim)
                .filter(item -> !item.isEmpty())
                .toList();
    }
}
