package com.studyagent.api.controller.demo;

import com.studyagent.api.common.Result;
import com.studyagent.api.dto.demo.note.NoteBlogTtsVO;
import com.studyagent.api.dto.demo.note.NoteConversationSummaryVO;
import com.studyagent.api.dto.demo.note.NoteConversationVO;
import com.studyagent.api.dto.demo.note.NoteDocumentPatchRequest;
import com.studyagent.api.dto.demo.note.NoteDraftRequest;
import com.studyagent.api.dto.demo.note.NoteGenerateRequest;
import com.studyagent.api.dto.demo.note.NoteGenerateResponseVO;
import com.studyagent.api.dto.demo.note.NoteProposalCommitRequest;
import com.studyagent.api.dto.demo.note.NoteQuizSubmitRequest;
import com.studyagent.service.application.demo.DemoNoteService;
import com.studyagent.service.application.demo.NoteAccessService;
import com.studyagent.service.application.demo.note.NoteBlogTtsService;
import com.studyagent.service.application.demo.NoteVerlaCommandDispatcher;
import com.studyagent.service.application.demo.dto.NoteTurnContext;
import com.studyagent.service.application.verla.VerlaEditorPdfExportService;
import com.studyagent.service.application.demo.dto.NoteTurnPreparation;
import com.studyagent.service.domain.demo.note.NoteConversation;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import java.util.List;
import java.util.Map;

/**
 * 笔记生成 demo 控制器 —— {@code /v1/demo/note/*}。
 * <p>鉴权复用 AuthInterceptor（clerkUserId）。
 * <p>generate 不是流式端点：只把 {@code cmd.note.generate} 写入事务性 outbox 后立即返回派发回执；
 * {@code NOTE_*} 事件由主线通道回流（verla_event_inbox → SSE），因此天然获得保序、幂等、
 * Last-Event-ID 续传与多标签页广播。
 */
@Slf4j
@RestController
@RequestMapping("/v1/demo/note")
@RequiredArgsConstructor
public class DemoNoteController {

    private final DemoNoteService service;
    private final NoteAccessService noteAccessService;
    private final NoteVerlaCommandDispatcher commandDispatcher;
    private final VerlaEditorPdfExportService pdfExportService;
    private final NoteBlogTtsService blogTtsService;

    /** 博客语音合成：按自然段切成可拖动定位的音频片段；重复请求命中缓存。 */
    @PostMapping("/conversations/{id}/blog/tts")
    public Result<NoteBlogTtsVO> blogTts(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable Long id) {
        NoteConversation conversation = service.getOwned(clerkUserId, id);
        String blogMd = conversation.getBlogMd();
        if (blogMd == null || blogMd.isBlank()) {
            throw new com.studyagent.common.exception.BusinessException(
                    com.studyagent.common.api.ApiCode.PARAM_ERROR.getCode(), "博客尚未生成");
        }
        try {
            NoteBlogTtsService.Payload payload = blogTtsService.synthesize(id, blogMd, clerkUserId);
            return Result.success(NoteBlogTtsVO.builder()
                    .segments(payload.segments().stream()
                            .map(segment -> NoteBlogTtsVO.Segment.builder()
                                    .index(segment.index())
                                    .paragraphIndex(segment.paragraphIndex())
                                    .text(segment.text())
                                    .url(segment.url())
                                    .durationMs(segment.durationMs())
                                    .build())
                            .toList())
                    .totalDurationMs(payload.totalDurationMs())
                    .voice(payload.voice())
                    .fullUrl(payload.fullUrl())
                    .build());
        } catch (NoteBlogTtsService.TtsUnavailable e) {
            throw new com.studyagent.common.exception.BusinessException(
                    com.studyagent.common.api.ApiCode.INTERNAL_ERROR.getCode(), e.getMessage());
        }
    }

    /** 签名音频流：audio 标签无法带 Clerk 头，鉴权由 exp + HMAC 签名承担。 */
    @GetMapping("/blog-audio/{conversationId}/{fileName}")
    public ResponseEntity<org.springframework.core.io.Resource> blogAudio(
            @PathVariable Long conversationId,
            @PathVariable String fileName,
            @RequestParam(required = false) Long exp,
            @RequestParam(required = false) String sig,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String range) {
        if (!blogTtsService.verify(conversationId, fileName, exp, sig)) {
            return ResponseEntity.status(403).build();
        }
        try {
            Path file = blogTtsService.resolveAudio(conversationId, fileName);
            if (file == null) {
                return ResponseEntity.notFound().build();
            }
            long total = Files.size(file);
            if (total <= 0) {
                return ResponseEntity.notFound().build();
            }
            boolean isRange = range != null && range.startsWith("bytes=");
            long start = 0;
            long end = total - 1;
            if (isRange) {
                try {
                    var ranges = org.springframework.http.HttpRange.parseRanges(range);
                    if (ranges.size() != 1) {
                        throw new IllegalArgumentException("Expected one audio range");
                    }
                    start = ranges.get(0).getRangeStart(total);
                    end = ranges.get(0).getRangeEnd(total);
                    if (start >= total || start > end) {
                        throw new IllegalArgumentException("Unsatisfiable audio range");
                    }
                } catch (IllegalArgumentException invalid) {
                    return ResponseEntity.status(416).header(HttpHeaders.CONTENT_RANGE, "bytes */" + total).build();
                }
            }
            long length = end - start + 1;
            java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                    file, java.nio.file.StandardOpenOption.READ);
            channel.position(start);
            java.io.InputStream rawStream = java.nio.channels.Channels.newInputStream(channel);
            java.io.InputStream bounded = new java.io.FilterInputStream(rawStream) {
                private long remaining = length;

                @Override
                public int read() throws java.io.IOException {
                    if (remaining <= 0) {
                        return -1;
                    }
                    int b = super.read();
                    if (b >= 0) {
                        remaining--;
                    }
                    return b;
                }

                @Override
                public int read(byte[] b, int off, int len) throws java.io.IOException {
                    if (remaining <= 0) {
                        return -1;
                    }
                    int toRead = (int) Math.min(len, remaining);
                    int n = super.read(b, off, toRead);
                    if (n > 0) {
                        remaining -= n;
                    }
                    return n;
                }

                @Override
                public void close() throws java.io.IOException {
                    try {
                        super.close();
                    } finally {
                        channel.close();
                    }
                }
            };
            org.springframework.core.io.InputStreamResource resource =
                    new org.springframework.core.io.InputStreamResource(bounded);
            ResponseEntity.BodyBuilder builder = isRange
                    ? ResponseEntity.status(206)
                            .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + total)
                    : ResponseEntity.ok();
            return builder
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .header(HttpHeaders.CACHE_CONTROL, "private, max-age=3600")
                    .contentType(MediaType.parseMediaType("audio/wav"))
                    .contentLength(length)
                    .body(resource);
        } catch (java.io.IOException e) {
            return ResponseEntity.internalServerError().build();
        }
    }

    /** 进入页面时的会话分配：复用最近的草稿，没有才新建。 */
    @PostMapping("/conversations/draft")
    public Result<NoteConversationVO> draft(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @RequestBody(required = false) NoteDraftRequest req) {
        return Result.success(NoteConversationVO.from(blogTtsService,
                service.getOrCreateDraft(clerkUserId, req == null ? null : req.getOutputLanguage())));
    }

    /**
     * 当前用户的历史笔记（左侧历史栏）：按最近活动倒序，只含已提交过素材的记录。
     * <p>返回精简 VO（不含笔记正文），正文按需由快照端点取。
     */
    @GetMapping("/conversations")
    public Result<List<NoteConversationSummaryVO>> listConversations(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        return Result.success(service.listProcessedConversations(clerkUserId, limit).stream()
                .map(NoteConversationSummaryVO::from)
                .toList());
    }

    /**
     * 会话快照：{@code id} 同时接受 URL 里的主线 public id（{@code vc_xxx}）与 demo 主键数字。
     * <p>刷新页面时前端靠它拿回已生成的 {@code noteMd}。
     */
    @GetMapping("/conversations/{id}")
    public Result<NoteConversationVO> snapshot(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable String id) {
        NoteConversation conv = service.getOwned(clerkUserId, service.resolveConversationId(clerkUserId, id));
        // 对话栏靠 messages 重建；正文靠 noteMd，版本靠 noteVersion（编辑器乐观锁基线）；
        // 待审提案也一并带出，刷新页面仍能继续审阅
        return Result.success(NoteConversationVO.from(blogTtsService,
                conv, service.listMessages(conv.getId()), service.parsePendingProposal(conv)));
    }

    /**
     * 笔记导出 PDF：笔记没有 artifact/editor-content 行，不能走作业链路那条
     * {@code artifacts/{uid}/exports/pdf}；这里直接把前端编辑器当前的 TipTap JSON
     * 交给同一个 PDF 渲染服务（Gotenberg），保证两边导出样式一致。
     */
    @PostMapping("/conversations/{id}/exports/pdf")
    public ResponseEntity<byte[]> exportPdf(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable String id,
            @RequestBody(required = false) Map<String, Object> body) {
        NoteConversation conv = service.getOwned(
                clerkUserId, service.resolveConversationId(clerkUserId, id));
        Object doc = body == null ? null : body.get("doc");
        if (!(doc instanceof Map<?, ?>)) {
            throw new com.studyagent.common.exception.BusinessException(
                    com.studyagent.common.api.ApiCode.PARAM_ERROR.getCode(),
                    "doc (TipTap JSON) is required");
        }
        String title = body.get("title") instanceof String s && !s.isBlank()
                ? s.trim()
                : (conv.getTitle() == null || conv.getTitle().isBlank() ? "Note" : conv.getTitle());
        byte[] pdf = pdfExportService.renderTiptapToPdf(title, doc);
        String filename = title.replaceAll("[/\\\\?%*:|\"<>]", "_") + ".pdf";
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment()
                                .filename(filename, StandardCharsets.UTF_8)
                                .build()
                                .toString())
                .body(pdf);
    }

    /**
     * 右侧编辑器保存笔记（手动/防抖自动保存共用）。
     * <p>带 {@code baseVersion} 时是乐观锁：版本不匹配返回参数错误，前端重新拉快照后再保存。
     */
    @PatchMapping("/conversations/{id}")
    public Result<NoteConversationVO> saveNote(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable Long id,
            @RequestBody NoteDocumentPatchRequest req) {
        if (req == null) {
            throw new com.studyagent.common.exception.BusinessException(
                    com.studyagent.common.api.ApiCode.PARAM_ERROR.getCode(), "request body is required");
        }
        NoteConversation conv = service.saveUserNote(clerkUserId, id, req.getContentMd(), req.getBaseVersion());
        return Result.success(NoteConversationVO.from(blogTtsService, conv));
    }

    /**
     * 右侧编辑器保存复习大纲（手动/防抖自动保存共用）。
     */
    @PatchMapping("/conversations/{id}/study-guide")
    public Result<NoteConversationVO> saveStudyGuide(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable Long id,
            @RequestBody NoteDocumentPatchRequest req) {
        if (req == null) {
            throw new com.studyagent.common.exception.BusinessException(
                    com.studyagent.common.api.ApiCode.PARAM_ERROR.getCode(), "request body is required");
        }
        NoteConversation conv = service.saveUserStudyGuide(clerkUserId, id, req.getContentMd());
        return Result.success(NoteConversationVO.from(blogTtsService, conv));
    }

    /**
     * 重命名笔记标题（面包屑当前项直接编辑）。
     * <p>demo 标题与主线 title 同步更新；不涉及正文/版本。
     */
    @PatchMapping("/conversations/{id}/title")
    public Result<NoteConversationVO> renameTitle(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        String title = body == null || body.get("title") == null
                ? null : String.valueOf(body.get("title"));
        return Result.success(NoteConversationVO.from(blogTtsService,
                service.renameTitle(clerkUserId, id, title)));
    }

    /**
     * 提交待审提案：用户在编辑器里逐块接受/忽略后一次性提交。
     * <p>只应用 accepted 的块；一个都没接受就只清空提案，正文与版本都不动。
     * <p>不是流式端点：写库后直接返回最新会话（正文 + 版本），前端据此替换编辑器内容。
     */
    @PostMapping("/conversations/{id}/proposal/commit")
    public Result<NoteConversationVO> commitProposal(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable Long id,
            @RequestBody NoteProposalCommitRequest req) {
        if (req == null) {
            throw new com.studyagent.common.exception.BusinessException(
                    com.studyagent.common.api.ApiCode.PARAM_ERROR.getCode(), "request body is required");
        }
        NoteConversation conv = service.commitProposal(
                clerkUserId, id, req.getProposalId(), req.getBaseVersion(), toDecisions(req));
        return Result.success(NoteConversationVO.from(blogTtsService, conv));
    }

    private static List<Map<String, Object>> toDecisions(NoteProposalCommitRequest req) {
        if (req.getDecisions() == null) {
            return List.of();
        }
        return req.getDecisions().stream()
                .filter(decision -> decision != null)
                .map(decision -> {
                    Map<String, Object> row = new java.util.HashMap<>();
                    row.put("hunkId", decision.getHunkId());
                    row.put("status", decision.getStatus());
                    return row;
                })
                .toList();
    }

    /**
     * 知识图单图重试：额度不足时返回 INSUFFICIENT_QUOTA，前端打开会员升级弹窗。
     * <p>只重跑图片，不重写笔记、不追加聊天消息。
     */
    @PostMapping("/conversations/{id}/infographic/retry")
    public Result<NoteGenerateResponseVO> retryInfographic(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable String id,
            @RequestBody(required = false) Map<String, Object> body) {
        noteAccessService.assertCanUseNotes(clerkUserId);
        NoteConversation conv = service.getOwned(
                clerkUserId, service.resolveConversationId(clerkUserId, id));
        Object rawRequestId = body == null ? null : body.get("requestId");
        String requestId = rawRequestId == null ? null : String.valueOf(rawRequestId);
        String infographicStyle = body == null || body.get("infographicStyle") == null
                ? null : String.valueOf(body.get("infographicStyle"));
        String query = body == null || body.get("query") == null
                ? null : String.valueOf(body.get("query"));
        return Result.success(NoteGenerateResponseVO.from(
                commandDispatcher.dispatchInfographicRetry(conv, requestId, infographicStyle, query)));
    }

    /**
     * 按功能补生成：用户在上传时不生成某一项，之后仍可在对应 tab 单独生成。
     * <p>只补该项，不重写笔记、不追加聊天消息；infographic 复用单图重试的额度逻辑。
     */
    @PostMapping("/conversations/{id}/extras/generate")
    public Result<NoteGenerateResponseVO> generateExtra(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable String id,
            @RequestBody(required = false) Map<String, Object> body) {
        noteAccessService.assertCanUseNotes(clerkUserId);
        NoteConversation conv = service.getOwned(
                clerkUserId, service.resolveConversationId(clerkUserId, id));
        String feature = body == null || body.get("feature") == null
                ? null : String.valueOf(body.get("feature"));
        String requestId = body == null || body.get("requestId") == null
                ? null : String.valueOf(body.get("requestId"));
        boolean force = body != null && Boolean.TRUE.equals(body.get("force"));
        String infographicStyle = body == null || body.get("infographicStyle") == null
                ? null : String.valueOf(body.get("infographicStyle"));
        String query = body == null || body.get("query") == null
                ? null : String.valueOf(body.get("query"));
        Map<String, Object> podcastOptions = toStringObjectMap(body == null ? null : body.get("podcastOptions"));
        Map<String, Object> quizOptions = toStringObjectMap(body == null ? null : body.get("quizOptions"));
        return Result.success(NoteGenerateResponseVO.from(
                commandDispatcher.dispatchExtraGeneration(
                        conv, feature, requestId, podcastOptions, quizOptions, infographicStyle, query, force)));
    }

    private static Map<String, Object> toStringObjectMap(Object raw) {
        if (!(raw instanceof Map<?, ?> rawMap)) {
            return null;
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawMap.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return out.isEmpty() ? null : out;
    }

    /** 预览 YouTube 视频元信息（标题/作者/缩略图），供上传表单即时校验与展示。 */
    @GetMapping("/youtube/preview")
    public Result<Map<String, Object>> previewYoutube(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @RequestParam("url") String url) {
        noteAccessService.assertCanUseNotes(clerkUserId);
        return Result.success(service.fetchYoutubePreview(url));
    }

    /**
     * 提交模拟试卷作答并触发批改：客观题即时判分，含简答题时置 GRADING 并通过 MQ 主线异步批改。
     */
    @PostMapping("/conversations/{id}/quiz/submit")
    public Result<NoteConversationVO> submitQuiz(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable String id,
            @RequestBody(required = false) NoteQuizSubmitRequest req) {
        Long resolvedId = service.resolveConversationId(clerkUserId, id);
        DemoNoteService.QuizSubmissionResult submitted = service.submitQuizAttempt(
                clerkUserId,
                resolvedId,
                req == null ? null : req.getAnswers(),
                req == null ? null : req.getDurationSec());
        if (submitted.needsAiGrading()) {
            commandDispatcher.dispatchQuizGrading(submitted.conversation(), submitted.attemptId());
        }
        NoteConversation conv = submitted.conversation();
        return Result.success(NoteConversationVO.from(blogTtsService,
                conv, service.listMessages(conv.getId()), service.parsePendingProposal(conv)));
    }

    /**
     * 清空持久化的模拟试卷作答与批改记录（用于整卷重做）。
     */
    @DeleteMapping("/conversations/{id}/quiz/attempt")
    public Result<NoteConversationVO> clearQuizAttempt(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable String id) {
        Long resolvedId = service.resolveConversationId(clerkUserId, id);
        NoteConversation conv = service.clearQuizAttempt(clerkUserId, resolvedId);
        return Result.success(NoteConversationVO.from(blogTtsService,
                conv, service.listMessages(conv.getId()), service.parsePendingProposal(conv)));
    }

    /**
     * 基于现有笔记与错题/用户追问继续生成并追加新的模拟题（走 MQ 主线）。
     */
    @PostMapping("/conversations/{id}/quiz/append")
    public Result<NoteGenerateResponseVO> appendQuiz(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable String id,
            @RequestBody(required = false) Map<String, Object> body) {
        noteAccessService.assertCanUseNotes(clerkUserId);
        NoteConversation conv = service.getOwned(
                clerkUserId, service.resolveConversationId(clerkUserId, id));
        String requestId = body == null || body.get("requestId") == null
                ? null : String.valueOf(body.get("requestId"));
        String query = body == null || body.get("query") == null
                ? null : String.valueOf(body.get("query"));
        Map<String, Object> quizOptions = null;
        if (body != null && body.get("quizOptions") instanceof Map<?, ?> rawOpts) {
            quizOptions = new java.util.LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : rawOpts.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    quizOptions.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
        }
        java.util.List<Map<String, Object>> wrongQuestions = null;
        if (body != null && body.get("wrongQuestions") instanceof java.util.List<?> rawWrong) {
            wrongQuestions = new java.util.ArrayList<>();
            for (Object item : rawWrong) {
                if (item instanceof Map<?, ?> itemMap) {
                    Map<String, Object> row = new java.util.LinkedHashMap<>();
                    for (Map.Entry<?, ?> entry : itemMap.entrySet()) {
                        if (entry.getKey() != null && entry.getValue() != null) {
                            row.put(String.valueOf(entry.getKey()), entry.getValue());
                        }
                    }
                    if (!row.isEmpty()) {
                        wrongQuestions.add(row);
                    }
                }
            }
        }
        return Result.success(NoteGenerateResponseVO.from(
                commandDispatcher.dispatchQuizAppend(conv, quizOptions, query, wrongQuestions, requestId)));
    }

    /**
     * 派发一轮笔记回合。
     * <p>首轮（带 {@code objectId}/{@code text}/{@code youtubeUrl}）：落素材 + 把 query 落成第 1 条用户消息 →
     * 解析 → 归纳 → 写整篇笔记。<br>
     * 后续轮（只有 {@code message}）：落用户消息 + 带上编辑器基线（{@code documentContentMd} /
     * {@code documentBaseVersion}）与会话历史，agent 自行判断要不要改文档。
     */
    @PostMapping("/conversations/{id}/generate")
    public Result<NoteGenerateResponseVO> generate(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @PathVariable Long id,
            @RequestBody NoteGenerateRequest req) {
        if (req == null) {
            throw new com.studyagent.common.exception.BusinessException(
                    com.studyagent.common.api.ApiCode.PARAM_ERROR.getCode(), "request body is required");
        }
        noteAccessService.assertCanUseNotes(clerkUserId);
        boolean firstTurn = DemoNoteService.isFirstTurnInput(
                req.getSourceType(), req.getObjectId(), req.getText(), req.getYoutubeUrl());

        boolean hasExtendedFirstTurnFields = req.getYoutubeUrl() != null || req.getExamReferences() != null;
        NoteTurnPreparation prepared = firstTurn
                ? (hasExtendedFirstTurnFields
                        ? service.prepareFirstTurn(clerkUserId, id, req.getSourceType(), req.getObjectId(), req.getText(),
                                req.getFilename(), req.getCourseName(), req.getLearningGoal(),
                                req.getOutputLanguage(), req.getMessage(), req.getInfographicStyle(), req.getFeatures(),
                                req.getYoutubeUrl(), req.getExamReferences())
                        : service.prepareFirstTurn(clerkUserId, id, req.getSourceType(), req.getObjectId(), req.getText(),
                                req.getFilename(), req.getCourseName(), req.getLearningGoal(),
                                req.getOutputLanguage(), req.getMessage(), req.getInfographicStyle(), req.getFeatures()))
                : service.prepareFollowUpTurn(clerkUserId, id, req.getMessage());

        NoteTurnContext turn = NoteTurnContext.builder()
                .firstTurn(firstTurn)
                .message(req.getMessage())
                .outputLanguage(req.getOutputLanguage())
                // 首轮的文档基线恒为空：会话刚被重置，不存在可参考的编辑器基线
                .documentContentMd(firstTurn ? "" : req.getDocumentContentMd())
                .documentBaseVersion(firstTurn ? 0L : req.getDocumentBaseVersion())
                .history(prepared.getHistory())
                // 引用历史笔记：归属校验 + 双预算裁剪都在 service 里做，前端只传 id
                .referencedNotes(service.resolveReferencedNotes(clerkUserId, id, req.getReferencedNoteIds()))
                .referencedViews(service.resolveReferencedViews(
                        prepared.getConversation(),
                        req.getReferencedViews(),
                        firstTurn ? null : req.getDocumentContentMd()))
                .webSearch(Boolean.TRUE.equals(req.getWebSearch()))
                .features(req.getFeatures())
                .podcastOptions(req.getPodcastOptions())
                .quizOptions(req.getQuizOptions())
                .examReferences(firstTurn ? service.parseExamReferences(prepared.getConversation()) : null)
                .build();

        return Result.success(NoteGenerateResponseVO.from(
                commandDispatcher.dispatch(prepared.getConversation(), turn)));
    }
}
