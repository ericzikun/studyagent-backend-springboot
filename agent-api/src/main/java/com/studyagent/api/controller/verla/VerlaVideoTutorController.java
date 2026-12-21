package com.studyagent.api.controller.verla;

import com.studyagent.api.common.Result;
import com.google.gson.Gson;
import com.studyagent.api.dto.verla.request.VideoTutorCloneTurnRequest;
import com.studyagent.api.dto.verla.request.VideoTutorTtsRequest;
import com.studyagent.api.dto.verla.request.VideoTutorTurnRequest;
import com.studyagent.api.dto.verla.response.MessagePageVO;
import com.studyagent.api.dto.verla.response.SendMessageResponseVO;
import com.studyagent.api.dto.verla.response.VerlaMessageVO;
import com.studyagent.api.dto.verla.response.VideoTutorSnapshotVO;
import com.studyagent.api.web.verla.VerlaPublicId;
import com.studyagent.common.api.ApiCode;
import com.studyagent.common.exception.BusinessException;
import com.studyagent.common.verla.id.VerlaPublicIdType;
import com.studyagent.service.application.verla.VerlaConversationService;
import com.studyagent.service.application.verla.VerlaTurnOrchestrator;
import com.studyagent.service.application.verla.VideoTutorSnapshotService;
import com.studyagent.service.application.verla.clone.CloneLessonStore;
import com.studyagent.service.application.verla.clone.KnowledgeImageTool;
import com.studyagent.service.application.verla.clone.VideoTutorCloneAgentService;
import com.studyagent.service.application.verla.tts.VideoTutorTtsService;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.VerlaMessage;
import com.studyagent.service.domain.verla.repo.VerlaMessageRepository;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedWriter;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Video Tutor：交互式白板教学（左栏对话 + 右栏白板）。
 * <p>
 * 历史隔离（{@code scene=VIDEO_TUTOR}）：左栏可见、可回看，但不进主对话线程。
 * <p>
 * <b>不做 legacy 会话兼容</b>：这是新产品，历史里不可能存在 legacy 形态的白板会话
 * （作业追问那边要兼容是因为它挂在既有 assignment 会话上）。少一个分支就少一处将来会腐的逻辑。
 * <p>
 * <b>没有 retry 端点</b>：白板一轮的产物是"板上现有什么"，重打同一轮会重复上板，v1 不提供。
 */
@Slf4j
@RestController
@RequestMapping("/v1/verla/conversations")
@RequiredArgsConstructor
public class VerlaVideoTutorController {

    private final VerlaTurnOrchestrator turnOrchestrator;
    private final VerlaConversationService conversationService;
    private final VideoTutorSnapshotService snapshotService;
    private final VerlaMessageRepository messageRepository;
    private final VideoTutorTtsService ttsService;
    private final VideoTutorCloneAgentService cloneAgent;
    private final CloneLessonStore cloneStore;
    private final KnowledgeImageTool knowledgeImages;
    private final CloneRuns runs = new CloneRuns();
    private static final Gson GSON = new Gson();

    /**
     * 发起一轮白板教学。返回本轮 turnId / userMessageId / agentSessionId。
     * <p>
     * {@code message} 可为空（首轮）；同一 conversation 上已有未完成的白板 turn 时
     * 返回 {@code ILLEGAL_STATE}（error data 带 {@code runningTurnId}）。
     */
    @PostMapping("/{cid}/video-tutor/messages")
    public Result<SendMessageResponseVO> sendMessage(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid,
            @RequestBody @Valid VideoTutorTurnRequest req) {
        ensureLogin(clerkUserId);
        // 新前端用 Java 直连 TTS：本轮不要再让 Python 合成一遍（不走 MQ/OSS）。
        // Java 未配置密钥时回落旧链路，避免"关了 Python 又没人合成"。
        boolean javaTts = "java".equalsIgnoreCase(req.getTtsProvider()) && ttsService.isReady();
        if ("java".equalsIgnoreCase(req.getTtsProvider()) && !javaTts) {
            log.warn("[video-tutor/tts] java provider requested but not ready; falling back to backend synthesis");
        }
        boolean backendSound = Boolean.TRUE.equals(req.getSoundEnabled()) && !javaTts;
        return Result.success(SendMessageResponseVO.from(
                turnOrchestrator.startVideoTutorTurn(
                        clerkUserId, cid, req.getMessage(), req.getOutputLanguage(),
                        backendSound,
                        req.getTeachingStyle(),
                        Boolean.TRUE.equals(req.getStyleChanged()))));
    }

    /**
     * 刷新 / 重开恢复：一次拿到消息 + 板子 + SSE 续传游标。
     * <p>
     * artifact 优先，不重放事件（板子的唯一真相是会话级单行 artifact）。
     */
    @GetMapping("/{cid}/video-tutor/snapshot")
    public Result<VideoTutorSnapshotVO> snapshot(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid) {
        ensureLogin(clerkUserId);
        conversationService.getOwned(clerkUserId, cid);
        return Result.success(VideoTutorSnapshotVO.from(snapshotService.getSnapshot(cid)));
    }

    /** 左栏历史向上翻页（快照只给最近 100 条）。 */
    @GetMapping("/{cid}/video-tutor/messages")
    public Result<MessagePageVO> listMessages(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid,
            @RequestParam(value = "cursor", required = false) Long cursor,
            @RequestParam(value = "limit", defaultValue = "20") int limit) {
        ensureLogin(clerkUserId);
        conversationService.getOwned(clerkUserId, cid);
        int safeLimit = Math.max(1, Math.min(limit, 100));
        List<VerlaMessage> page = messageRepository.findVideoTutorByCursor(cid, cursor, safeLimit);
        Long nextCursor = page.isEmpty() ? null : page.get(page.size() - 1).getId();
        return Result.success(MessagePageVO.builder()
                .items(page.stream().map(VerlaMessageVO::from).toList())
                .nextCursor(nextCursor)
                .build());
    }

    @PostMapping("/{cid}/video-tutor/sessions/{sid}/cancel")
    public Result<SendMessageResponseVO> cancelSession(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid,
            @VerlaPublicId(VerlaPublicIdType.SESSION) @PathVariable Long sid) {
        ensureLogin(clerkUserId);
        return Result.success(SendMessageResponseVO.from(
                turnOrchestrator.cancelVideoTutorTurn(clerkUserId, cid, sid)));
    }

    /**
     * 按拍朗读：Java 直接把 CosyVoice 的 PCM 流回给浏览器。
     *
     * 前端按 clone 的方式用 WebAudio 边收边排程，所以这里必须是流式响应，不能等整句合成完。
     * 只看会话归属，不落库、不计费、不产生 MQ 消息。
     */
    @PostMapping(value = "/{cid}/video-tutor/tts", produces = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<StreamingResponseBody> tts(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid,
            @RequestBody VideoTutorTtsRequest req) {
        ensureLogin(clerkUserId);
        conversationService.getOwned(clerkUserId, cid);
        String text = req.getText() == null ? "" : req.getText().trim();
        if (text.isEmpty()) {
            return ResponseEntity.badRequest().build();
        }
        if (text.length() > 2000) {
            text = text.substring(0, 2000);
        }
        VideoTutorTtsService.Stream stream;
        try {
            stream = ttsService.open(text, req.getSpeed(), req.getTutorId());
        } catch (VideoTutorTtsService.TtsUnavailableException e) {
            log.warn("[video-tutor/tts] unavailable cid={} textChars={} reason={}",
                    cid, text.length(), e.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        StreamingResponseBody body = out -> {
            try {
                stream.writeTo(out);
            } finally {
                stream.close();
            }
        };
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header("Server-Timing", stream.serverTiming())
                .header("x-audio-format", "pcm")
                .header("x-tts-sample-rate", String.valueOf(ttsService.sampleRate()))
                .header("x-tts-provider", "cosyvoice-java")
                .header("Cache-Control", "no-store, no-transform")
                .header("X-Accel-Buffering", "no")
                .body(body);
    }

    public record KnowledgeAction(String action, String language) {}

    private VerlaConversation ownedLesson(String user, Long cid) {
        ensureLogin(user);
        var conversation = conversationService.getOwned(user, cid);
        if (!"video_tutor".equalsIgnoreCase(conversation.getPrimaryIntent())) throw new BusinessException(ApiCode.PARAM_ERROR);
        return conversation;
    }

    @GetMapping("/{cid}/video-tutor/clone/knowledge-images")
    public Result<KnowledgeImageTool.View> knowledgeGallery(
            @RequestAttribute("clerkUserId") String user,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid) {
        ownedLesson(user, cid);
        return Result.success(knowledgeImages.read(cid, user));
    }

    @GetMapping("/{cid}/video-tutor/clone/knowledge-images/{imageId}/content")
    public ResponseEntity<byte[]> knowledgeOriginal(
            @RequestAttribute("clerkUserId") String user,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid,
            @PathVariable("imageId") String imageId) {
        ownedLesson(user, cid);
        return knowledgeImages.original(cid, imageId)
                .map(image -> ResponseEntity.ok()
                        .header("Cache-Control", "private, no-store")
                        .header("X-Content-Type-Options", "nosniff")
                        .contentType(MediaType.parseMediaType(image.mime()))
                        .body(image.bytes()))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PostMapping("/{cid}/video-tutor/clone/knowledge-images")
    public Result<KnowledgeImageTool.View> knowledgeAction(
            @RequestAttribute("clerkUserId") String user,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid,
            @RequestBody KnowledgeAction request) {
        var lesson = ownedLesson(user, cid);
        return Result.success(switch (String.valueOf(request.action())) {
            case "enable", "disable" -> knowledgeImages.toggle(cid, user, "enable".equals(request.action()));
            case "generate" -> knowledgeImages.manual(cid, user, request.language(), lesson.getTitle(), cloneStore.read(cid).messages());
            default -> throw new BusinessException(ApiCode.PARAM_ERROR);
        });
    }

    /** clone 模式的刷新恢复：左栏消息 + 全部 TutorCommand。 */
    @GetMapping("/{cid}/video-tutor/clone/snapshot")
    public Result<Map<String, Object>> cloneSnapshot(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid) {
        ensureLogin(clerkUserId);
        conversationService.getOwned(clerkUserId, cid);
        CloneLessonStore.State state = cloneStore.read(cid);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("conversationId", cid);
        data.put("messages", state.messages());
        data.put("events", state.playbackEvents());
        return Result.success(data);
    }

    /**
     * clone 的一轮：Java 自己跑 agent，按 JSON Lines 把 TutorCommand 流回浏览器。
     * 不写 MQ、不经过 Python。
     */
    @PostMapping(value = "/{cid}/video-tutor/clone/turn", produces = "application/x-ndjson;charset=UTF-8")
    public ResponseEntity<StreamingResponseBody> cloneTurn(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid,
            @RequestBody VideoTutorCloneTurnRequest req) {
        ensureLogin(clerkUserId);
        VerlaConversation conversation = conversationService.getOwned(clerkUserId, cid);
        if (!cloneAgent.isReady()) {
            log.warn("[video-tutor/clone] agent not ready cid={}", cid);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        String id = req.getTurnId();
        if (id != null && !id.matches("[A-Za-z0-9_-]{8,80}")) return ResponseEntity.badRequest().build();
        synchronized (runs.lock(cid)) {
            var run = runs.begin(cid, id);
            if (run == null) return ResponseEntity.status(HttpStatus.CONFLICT).build();
            try {
                return prepareCloneTurn(cid, conversation, req, run, clerkUserId);
            } catch (RuntimeException e) {
                runs.end(cid, run);
                throw e;
            }
        }
    }

    @PostMapping("/{cid}/video-tutor/clone/interrupt")
    public ResponseEntity<Void> interrupt(
            @RequestAttribute("clerkUserId") String clerkUserId,
            @VerlaPublicId(VerlaPublicIdType.CONVERSATION) @PathVariable Long cid,
            @RequestBody ClonePlayback.Checkpoint point) {
        ensureLogin(clerkUserId);
        conversationService.getOwned(clerkUserId, cid);
        if (!point.valid()) return ResponseEntity.badRequest().build();
        synchronized (runs.lock(cid)) {
            var active = runs.get(cid);
            if (active != null && !point.turnId().equals(active.id)) return ResponseEntity.noContent().build();
            var pending = active == null ? List.<Map<String,Object>>of() : active.stop();
            if (active != null) runs.end(cid, active);
            cloneStore.update(cid, state -> {
                if (!ClonePlayback.latest(state, point.turnId())) return state;
                return ClonePlayback.cut(state.append(List.of(), pending), point);
            });
        }
        return ResponseEntity.noContent().build();
    }

    private ResponseEntity<StreamingResponseBody> prepareCloneTurn(
            Long cid, VerlaConversation conversation, VideoTutorCloneTurnRequest req, CloneRuns.Run run, String clerkUserId) {
        String message = req.getMessage() == null ? "" : req.getMessage().trim();
        if (message.length() > 2000) {
            message = message.substring(0, 2000);
        }
        CloneLessonStore.State before;
        List<Map<String, Object>> userMessages = new ArrayList<>();
        if (!message.isEmpty() || run.id != null) {
            Map<String, Object> user = new LinkedHashMap<>();
            user.put("role", "user");
            if (run.id != null) user.put("turnId", run.id);
            user.put("text", message);
            user.put("at", Instant.now().toString());
            userMessages.add(user);
        }
        if (run.id == null) {
            before = cloneStore.read(cid);
            if (!userMessages.isEmpty()) cloneStore.save(cid, before.append(userMessages, List.of()));
        } else {
            before = cloneStore.update(cid, state -> {
                if (state.messages().stream().anyMatch(m -> run.id.equals(m.get("turnId")))) return state;
                return state.append(userMessages, List.of());
            });
            if (before.messages().stream().anyMatch(m -> run.id.equals(m.get("turnId")))) {
                runs.end(cid, run);
                return ResponseEntity.status(HttpStatus.CONFLICT).build();
            }
        }
        String transcript = ClonePlayback.context(before, req.getBoardContext());
        String intent = before.events().isEmpty() && before.messages().isEmpty() ? "START"
                : switch (String.valueOf(req.getIntent())) {
                    case "CONTINUE", "CORRECTION", "CHECK_ANSWER", "POINTING" -> req.getIntent();
                    default -> "FOLLOW_UP";
                };
        VideoTutorCloneAgentService.TurnInput input = new VideoTutorCloneAgentService.TurnInput(
                cid,
                conversation.getTitle() == null || conversation.getTitle().isBlank()
                        ? "白板课" : conversation.getTitle(),
                message,
                req.getLanguage() == null || req.getLanguage().isBlank() ? "zh-CN" : req.getLanguage(),
                req.getTeachingStyle(),
                transcript, intent, "video_tutor".equalsIgnoreCase(conversation.getPrimaryIntent())
                        ? knowledgeImages.listener(cid, clerkUserId, req.getLanguage()) : null
        );
        StreamingResponseBody body = out -> {
            BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
            Object lock = new Object();
            try {
                run.start();
                ttsService.warmUp();
                VideoTutorCloneAgentService.TurnResult result = cloneAgent.run(input, line -> {
                    try {
                        synchronized (lock) {
                            writer.write(GSON.toJson(run.record(line)));
                            writer.newLine();
                            writer.flush();
                        }
                    } catch (java.io.IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
                List<Map<String, Object>> messages = new ArrayList<>(userMessages);
                if (!result.assistantText().isBlank()) {
                    Map<String, Object> assistant = new LinkedHashMap<>();
                    assistant.put("role", "assistant");
                    if (run.id != null) assistant.put("turnId", run.id);
                    assistant.put("text", result.assistantText());
                    if (!result.completed()) assistant.put("incomplete", true);
                    assistant.put("at", Instant.now().toString());
                    messages.add(assistant);
                }
                var saved = new AtomicReference<CloneLessonStore.State>();
                synchronized (runs.lock(cid)) {
                    if (runs.get(cid) == run) {
                        if (run.id == null) {
                            saved.set(before.append(messages, result.commands()));
                            cloneStore.save(cid, saved.get());
                        } else {
                            cloneStore.update(cid, state -> {
                                if (!ClonePlayback.latest(state, run.id)) return state;
                                var last = state.messages().get(state.messages().size()-1);
                                if (Boolean.TRUE.equals(last.get("interrupted"))) return state;
                                saved.set(before.append(messages, run.snapshot()));
                                return saved.get();
                            });
                        }
                        runs.end(cid, run);
                    }
                }
                if (saved.get() != null && result.completed() && !result.assistantText().isBlank()
                        && input.knowledge() != null && input.knowledge().first()) {
                    knowledgeImages.ensureFirst(cid, input.language(), input.title(), saved.get().messages());
                }
            } catch (Exception e) {
                if (e instanceof java.util.concurrent.CancellationException || Thread.currentThread().isInterrupted()) return;
                log.warn("[video-tutor/clone] turn aborted cid={}: {}", cid, e.getMessage());
                try {
                    synchronized (lock) {
                        writer.write(GSON.toJson(Map.of("_meta", "error",
                                "message", e.getMessage() == null ? "clone turn failed" : e.getMessage())));
                        writer.newLine();
                        writer.flush();
                    }
                } catch (Exception ignored) {
                    // 客户端已断开
                }
            } finally {
                run.finish();
                synchronized (runs.lock(cid)) { runs.end(cid, run); }
                try {
                    writer.flush();
                } catch (Exception ignored) {
                    // 客户端已断开
                }
            }
        };
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/x-ndjson;charset=UTF-8"))
                .header("Cache-Control", "no-store, no-transform")
                .header("X-Accel-Buffering", "no")
                .body(body);
    }

    private static void ensureLogin(String clerkUserId) {
        if (clerkUserId == null || clerkUserId.isBlank()) {
            throw new BusinessException(ApiCode.USER_NOT_LOGGED_IN);
        }
    }
}
