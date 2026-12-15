package com.studyagent.api.dto.demo.note;

import lombok.Data;

/**
 * 一次「笔记回合」的请求体。
 * <p><b>首轮</b>：带 {@code objectId}（文件，必填）与可选 {@code message}（= 表单 query），
 * 以及课程名/学习目标/语言；<b>后续轮</b>：只带 {@code message} + 编辑器基线
 * （{@code documentContentMd} / {@code documentBaseVersion}）。
 */
@Data
public class NoteGenerateRequest {

    /** {@code file} 或 {@code text}；缺省时按 objectId / text 是否存在推断。 */
    private String sourceType;

    /** sourceType=file 时的附件 objectId（由 /v1/verla/v2/uploads 链路产出）。 */
    private String objectId;

    /** sourceType=text 时粘贴的原始文本。 */
    private String text;

    /**
     * 本轮用户说了什么。
     * <p>首轮 = 上传表单里的 query（可选，为空则直接按素材建笔记）；后续轮必填。
     */
    private String message;

    /**
     * 编辑器当前基线 md（后续轮发消息前由前端 flushSave 后带上）。
     * <p>与 ai-tutor 同「全量快照」语义：AI 在服务端合并后返回整篇。
     */
    private String documentContentMd;

    /** 编辑器持有的版本号，作为 AI 写入的乐观锁基线（首轮为 0）。 */
    private Long documentBaseVersion;

    /** 文件展示名（可选，仅用于来源标签与初始标题）。 */
    private String filename;

    /** 输出语言（可选，如 zh-CN / chinese）；缺省沿用会话偏好。 */
    private String outputLanguage;

    /**
     * 上传表单：知识图风格。
     * <p>classic / game_hud / hand_comic / mii_3d；缺省 classic，
     * 未知值回落 classic，空值在重新生成时沿用会话已有风格。
     */
    private String infographicStyle;

    /**
     * 首轮要额外生成的功能：mindmap / podcast / quiz / infographic。
     * <p>缺省（null）表示沿用旧行为生成全部；空列表表示只生成笔记正文。
     */
    private java.util.List<String> features;

    /** 上传表单：课程名称（可选）。 */
    private String courseName;

    /**
     * 上传表单：学习目标自由文本（最长 120 字）。
     * <p>兼容旧枚举码；缺省时按 take_notes 处理。
     */
    private String learningGoal;

    /**
     * 本轮显式引用的历史笔记（demo_note_conversation.id）。
     * <p>服务端只认当前用户自己的会话，并做条数 / 字符双预算裁剪后才下发给 Python。
     */
    private java.util.List<Long> referencedNoteIds;

    /**
     * 本轮显式引用的当前会话右侧功能视图（note / quiz / mindmap / podcast）。
     * <p>服务端从当前会话实时提取最新内容（含最新做题与错题结果）并裁剪后下发给 Python。
     */
    private java.util.List<String> referencedViews;

    /**
     * 本轮是否允许 agent 联网搜索（用户在输入框里显式打开）。
     * <p>缺省 false —— 不给搜索工具，模型也就不会去搜。
     */
    private Boolean webSearch;

    /**
     * 首轮播客定制选项（format: deep_dive/brief/critique/debate, length: short/default/long, focusPrompt）。
     */
    private java.util.Map<String, Object> podcastOptions;

    /**
     * 首轮测验定制选项（count: few/standard/many, difficulty: easy/medium/hard, types: [...]）。
     */
    private java.util.Map<String, Object> quizOptions;

    /** YouTube 视频链接（单独视频或与 objectId 搭配组成 file_youtube 双来源）。 */
    private String youtubeUrl;

    /** 备考四类专项参考（sample / syllabus / weakness / rubric），每项可带 objectId/filename/text。 */
    private java.util.Map<String, Object> examReferences;
}
