package com.studyagent.api.controller.verla;

import com.studyagent.api.dto.verla.support.VerlaPublicIdVoSupport;
import com.studyagent.common.exception.BusinessException;
import com.studyagent.service.application.verla.VerlaConversationService;
import com.studyagent.service.application.verla.VerlaTurnOrchestrator;
import com.studyagent.service.application.verla.VideoTutorSnapshotService;
import com.studyagent.service.application.verla.dto.SendMessageResult;
import com.studyagent.service.application.verla.dto.VideoTutorSnapshotView;
import com.studyagent.service.application.verla.clone.CloneLessonStore;
import com.studyagent.service.application.verla.clone.KnowledgeImageTool;
import com.studyagent.service.application.verla.clone.VideoTutorCloneAgentService;
import com.studyagent.service.application.verla.tts.VideoTutorTtsService;
import com.studyagent.service.application.verla.entitlement.EntitlementService;
import com.studyagent.service.domain.verla.VerlaMessage;
import com.studyagent.service.domain.verla.repo.VerlaMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.studyagent.service.domain.verla.VerlaConversation;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Video Tutor HTTP 层：路由 / 请求体绑定 / 登录与归属校验 / 快照字段。
 * <p>
 * 这条测试的价值不在"能 200"，而在几处**静默失败**：缺 {@code clerkUserId} 时必须拒绝、
 * 快照必须带 {@code resumeAfterEventId}（少了它前端重连会从头重放整轮）、
 * 消息必须正序（反了左栏一问一答颠倒但依然有数据、不报错）。
 */
class VerlaVideoTutorHttpBindingTest {

    private StubVerlaTurnOrchestrator turnOrchestrator;
    private VerlaConversationService conversationService;
    private VideoTutorSnapshotService snapshotService;
    private VerlaMessageRepository messageRepository;
    private VideoTutorTtsService ttsService;
    private VideoTutorCloneAgentService cloneAgent;
    private CloneLessonStore cloneStore;
    private MockMvc mockMvc;
    private final KnowledgeImageTool knowledge = mock(KnowledgeImageTool.class);

    @BeforeEach
    void setUp() {
        turnOrchestrator = new StubVerlaTurnOrchestrator();
        conversationService = mock(VerlaConversationService.class);
        snapshotService = mock(VideoTutorSnapshotService.class);
        messageRepository = mock(VerlaMessageRepository.class);
        ttsService = mock(VideoTutorTtsService.class);
        cloneAgent = mock(VideoTutorCloneAgentService.class);
        cloneStore = mock(CloneLessonStore.class);
        Mockito.lenient().when(cloneStore.update(any(), any())).thenAnswer(invocation -> {
            Long id = invocation.getArgument(0);
            java.util.function.UnaryOperator<CloneLessonStore.State> op = invocation.getArgument(1);
            var before = cloneStore.read(id);
            var next = op.apply(before);
            if (before != next) cloneStore.save(id, next);
            return before;
        });
        mockMvc = MockMvcBuilders.standaloneSetup(new VerlaVideoTutorController(
                        turnOrchestrator, conversationService, snapshotService, messageRepository, ttsService,
                        cloneAgent, cloneStore, knowledge))
                .build();
    }

    @Test
    void knowledgeRoutesUseOwnedClassroomAndPersistPreference() throws Exception {
        var lesson = mock(VerlaConversation.class);
        when(lesson.getPrimaryIntent()).thenReturn("video_tutor");
        when(conversationService.getOwned("user_1", 24L)).thenReturn(lesson);
        var view = new KnowledgeImageTool.View(true, false, List.of(), null, 3);
        when(knowledge.toggle(24L, "user_1", false)).thenReturn(view);
        when(knowledge.read(24L, "user_1")).thenReturn(view);
        String path = "/v1/verla/conversations/24/video-tutor/clone/knowledge-images";
        mockMvc.perform(post(path).requestAttr("clerkUserId", "user_1")
                        .contentType("application/json").content("{\"action\":\"disable\"}"))
                .andExpect(jsonPath("$.data.automatic").value(false));
        mockMvc.perform(get(path).requestAttr("clerkUserId", "user_1"))
                .andExpect(jsonPath("$.data.remaining").value(3));
        org.mockito.Mockito.verify(conversationService, org.mockito.Mockito.times(2)).getOwned("user_1", 24L);
    }

    @Test
    void turnEndpoint_shouldBindRouteAndBodyAndReturnPublicIds() throws Exception {
        turnOrchestrator.result = SendMessageResult.builder()
                .turnId(456L).userMessageId(1001L).agentSessionId(789L).build();

        mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/messages")
                        .requestAttr("clerkUserId", "user_1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"message": "k 不存在怎么办？"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.statusCode").value(0))
                .andExpect(jsonPath("$.data.turnId").value(VerlaPublicIdVoSupport.turn(456L, true)))
                .andExpect(jsonPath("$.data.agentSessionId").value(
                        VerlaPublicIdVoSupport.session(789L, true)));

        assertThat(turnOrchestrator.lastUserId).isEqualTo("user_1");
        assertThat(turnOrchestrator.lastConversationId).isEqualTo(24L);
        assertThat(turnOrchestrator.lastMessage).isEqualTo("k 不存在怎么办？");
        // 老客户端不带这个字段 ⇒ 必须按静音处理，链路与加语音之前一致
        assertThat(turnOrchestrator.lastSoundEnabled).isFalse();
    }

    @Test
    void soundEnabledFlag_shouldReachTheOrchestrator() throws Exception {
        turnOrchestrator.result = SendMessageResult.builder().turnId(456L).agentSessionId(789L).build();

        mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/messages")
                        .requestAttr("clerkUserId", "user_1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"message": "接着讲", "soundEnabled": true}
                                """))
                .andExpect(status().isOk());

        assertThat(turnOrchestrator.lastSoundEnabled).isTrue();
    }

    @Test
    void javaTtsProvider_shouldDisableBackendSynthesis() throws Exception {
        when(ttsService.isReady()).thenReturn(true);
        turnOrchestrator.result = SendMessageResult.builder().turnId(456L).agentSessionId(789L).build();

        mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/messages")
                        .requestAttr("clerkUserId", "user_1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"message": "接着讲", "soundEnabled": true, "ttsProvider": "java"}
                                """))
                .andExpect(status().isOk());

        assertThat(turnOrchestrator.lastSoundEnabled)
                .as("Java 直连 TTS 时不能再让 Python 合成一遍")
                .isFalse();
    }

    @Test
    void cloneTurn_retriesAfterSnapshotFailureAndStreamsReplayableEvents() throws Exception {
        when(conversationService.getOwned("user_1", 24L)).thenReturn(mock(VerlaConversation.class));
        when(cloneAgent.isReady()).thenReturn(true);
        when(cloneStore.read(24L)).thenThrow(new IllegalStateException("snapshot unavailable"))
                .thenReturn(new CloneLessonStore.State(List.of(), List.of()));
        Map<String, Object> event = Map.of("commandName", "speak", "orderIndex", 0, "text", "hello");
        when(cloneAgent.run(any(), any())).thenAnswer(invocation -> {
            invocation.getArgument(1, VideoTutorCloneAgentService.CloneEmitter.class).emit(event);
            return new VideoTutorCloneAgentService.TurnResult(List.of(event), "hello", "stub", true);
        });
        var request = post("/v1/verla/conversations/24/video-tutor/clone/turn")
                .requestAttr("clerkUserId", "user_1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"message\":\"start\"}");
        assertThrows(jakarta.servlet.ServletException.class, () -> mockMvc.perform(request));
        var response = mockMvc.perform(request).andExpect(status().isOk()).andReturn();
        response.getAsyncResult(5000);
        assertThat(response.getResponse().getContentAsString()).contains("hello").endsWith("\n");
        verify(cloneStore).save(eq(24L), Mockito.argThat(state ->
                state.messages().size() == 2 && state.events().equals(List.of(event))));
    }

    @Test
    void cloneTurn_shouldReturn503WhenAgentNotReady() throws Exception {
        when(cloneAgent.isReady()).thenReturn(false);
        mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/clone/turn")
                        .requestAttr("clerkUserId", "user_1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"message": "讲 RAG"}
                                """))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void cloneSnapshot_shouldReturnMessagesAndEvents() throws Exception {
        when(cloneStore.read(24L)).thenReturn(new CloneLessonStore.State(
                List.of(Map.of("role", "user", "text", "RAG")),
                List.of(Map.of("commandName", "speak", "text", "你好"))));

        mockMvc.perform(get("/v1/verla/conversations/24/video-tutor/clone/snapshot")
                        .requestAttr("clerkUserId", "user_1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.statusCode").value(0))
                .andExpect(jsonPath("$.data.messages[0].text").value("RAG"))
                .andExpect(jsonPath("$.data.events[0].commandName").value("speak"));
    }

    @Test
    void ttsEndpoint_shouldReturn503WhenProviderUnavailable() throws Exception {
        when(ttsService.open(any(), any(), any()))
                .thenThrow(new VideoTutorTtsService.TtsUnavailableException("no key"));

        mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/tts")
                        .requestAttr("clerkUserId", "user_1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"text": "同学们好"}
                                """))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void teachingStyleAndSwitchFlag_shouldReachTheOrchestrator() throws Exception {
        turnOrchestrator.result = SendMessageResult.builder().turnId(456L).agentSessionId(789L).build();

        mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/messages")
                        .requestAttr("clerkUserId", "user_1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"message": "继续讲", "teachingStyle": "socratic", "styleChanged": true}
                                """))
                .andExpect(status().isOk());

        assertThat(turnOrchestrator.lastTeachingStyle).isEqualTo("socratic");
        assertThat(turnOrchestrator.lastStyleChanged).isTrue();
    }

    @Test
    void firstTurnWithoutStudentText_shouldStillBeAccepted() throws Exception {
        // 首轮学生没说话：空串必须能进到 orchestrator（Python 会回落成开场指令），
        // 这里加 @NotBlank 的话，第一次打开页面就发不出请求
        turnOrchestrator.result = SendMessageResult.builder().turnId(1L).agentSessionId(2L).build();

        mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/messages")
                        .requestAttr("clerkUserId", "user_1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.statusCode").value(0));

        assertThat(turnOrchestrator.lastMessage).isEmpty();
    }

    @Test
    void cancelEndpoint_shouldBindSessionPublicId() throws Exception {
        turnOrchestrator.result = SendMessageResult.builder().turnId(456L).agentSessionId(789L).build();

        mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/sessions/789/cancel")
                        .requestAttr("clerkUserId", "user_1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.statusCode").value(0));

        assertThat(turnOrchestrator.lastCancelledSessionId).isEqualTo(789L);
        assertThat(turnOrchestrator.lastCancelledConversationId).isEqualTo(24L);
    }

    @Test
    void missingLoginAttribute_isRejectedBySpringBeforeReachingTheController() throws Exception {
        // 实测：@RequestAttribute 缺失时 Spring 自己就返回 400，压根到不了 ensureLogin。
        // 所以这里只能断状态码 —— 断 BusinessException 的那条路是走不到的。
        mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/messages")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}"))
                .andExpect(status().isBadRequest());

        assertThat(turnOrchestrator.lastConversationId).isNull();
    }

    @Test
    void blankLoginAttribute_isRejectedByEnsureLogin() {
        // 属性在、但被填空串：这才是 ensureLogin 真正负责的情形。
        // standaloneSetup 没装 GlobalExceptionHandler，异常会包成 ServletException 抛出，故断言根因。
        Throwable thrown = assertThrows(Exception.class, () ->
                mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/messages")
                        .requestAttr("clerkUserId", "   ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"hi\"}")));

        Throwable root = thrown;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        assertThat(root).isInstanceOf(BusinessException.class);
        assertThat(turnOrchestrator.lastConversationId).isNull();
    }

    @Test
    void snapshotShouldCarryBoardReferenceCounterAndResumeCursor() throws Exception {
        List<Map<String, Object>> board = List.of(
                Map.of("ref", "b2", "op", "eq", "latex", "y=a(x-h)^2+k"));
        List<Map<String, Object>> pages = List.of(
                Map.of("id", "p1", "index", 0, "items", board));
        when(snapshotService.getSnapshot(24L)).thenReturn(new VideoTutorSnapshotView(
                24L,
                987L,
                board,
                pages,
                0,
                7,
                3,
                List.of(VerlaMessage.builder()
                        .id(201L).conversationId(24L).turnId(456L).role("assistant")
                        .sourceSessionId(789L).textContent("顶点是 (h,k)。")
                        .scene("VIDEO_TUTOR").createdAt(LocalDateTime.parse("2026-10-10T09:00:00"))
                        .build()),
                // 已落库的语音轨道：直播走 ASSET_READY（一次性帧），重进会话只能靠它
                Map.of("step:0", Map.of("url", "https://oss.example/a.mp3", "durationMs", 4100))));

        mockMvc.perform(get("/v1/verla/conversations/24/video-tutor/snapshot")
                        .requestAttr("clerkUserId", "user_1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.statusCode").value(0))
                .andExpect(jsonPath("$.data.conversationId").value(
                        VerlaPublicIdVoSupport.conversation(24L, true)))
                // 少了它前端重连会从 0 重放整轮事件
                .andExpect(jsonPath("$.data.resumeAfterEventId").value(987))
                // 前端必须用后端给的计数器，别自己数
                .andExpect(jsonPath("$.data.refSeq").value(7))
                .andExpect(jsonPath("$.data.boardVersion").value(3))
                .andExpect(jsonPath("$.data.board[0].ref").value("b2"))
                // A4 页计划：刷新后前端要靠它恢复全部页面
                .andExpect(jsonPath("$.data.pages[0].id").value("p1"))
                .andExpect(jsonPath("$.data.pageIndex").value(0))
                // 没有它，刷新/从历史重进就永远没有语音（ASSET_READY 是一次性帧）
                .andExpect(jsonPath("$.data.audio['step:0'].url").value("https://oss.example/a.mp3"))
                .andExpect(jsonPath("$.data.audio['step:0'].durationMs").value(4100))
                .andExpect(jsonPath("$.data.messages[0].text").value("顶点是 (h,k)。"));

        verify(conversationService).getOwned("user_1", 24L);
    }

    @Test
    void snapshotShouldRejectForeignConversationWithoutReadingIt() {
        Mockito.doThrow(new RuntimeException("not owner"))
                .when(conversationService).getOwned("user_1", 24L);

        assertThrows(Exception.class, () ->
                mockMvc.perform(get("/v1/verla/conversations/24/video-tutor/snapshot")
                        .requestAttr("clerkUserId", "user_1")));

        verify(snapshotService, never()).getSnapshot(any());
    }

    @Test
    void historyEndpoint_shouldPageByCursorAndKeepOldestAsNextCursor() throws Exception {
        when(messageRepository.findVideoTutorByCursor(24L, 300L, 2)).thenReturn(List.of(
                VerlaMessage.builder().id(201L).conversationId(24L).turnId(456L).role("assistant")
                        .textContent("新的").scene("VIDEO_TUTOR")
                        .createdAt(LocalDateTime.parse("2026-10-10T09:01:00")).build(),
                VerlaMessage.builder().id(200L).conversationId(24L).turnId(455L).role("user")
                        .textContent("旧的").scene("VIDEO_TUTOR")
                        .createdAt(LocalDateTime.parse("2026-10-10T09:00:00")).build()));

        mockMvc.perform(get("/v1/verla/conversations/24/video-tutor/messages")
                        .requestAttr("clerkUserId", "user_1")
                        .param("cursor", "300")
                        .param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].text").value("新的"))
                .andExpect(jsonPath("$.data.nextCursor").value(200));

        verify(conversationService).getOwned("user_1", 24L);
        verify(messageRepository).findVideoTutorByCursor(eq(24L), eq(300L), eq(2));
    }

    @Test
    void historyEndpoint_shouldClampLimitAndTolerateNoHistory() throws Exception {
        when(messageRepository.findVideoTutorByCursor(eq(24L), eq((Long) null), anyInt()))
                .thenReturn(List.of());

        mockMvc.perform(get("/v1/verla/conversations/24/video-tutor/messages")
                        .requestAttr("clerkUserId", "user_1")
                        .param("limit", "1000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0))
                .andExpect(jsonPath("$.data.nextCursor").doesNotExist());

        verify(messageRepository).findVideoTutorByCursor(24L, null, 100);
    }

    private static final class StubVerlaTurnOrchestrator extends VerlaTurnOrchestrator {
        private String lastUserId;
        private Long lastConversationId;
        private String lastMessage;
        private Boolean lastSoundEnabled;
        private String lastTeachingStyle;
        private Boolean lastStyleChanged;
        private Long lastCancelledSessionId;
        private Long lastCancelledConversationId;
        private SendMessageResult result;

        StubVerlaTurnOrchestrator() {
            super(null, null, null, null, null, null, null, null, null, null, null, null, null,
                    mock(EntitlementService.class), null, event -> { }, null);
        }

        @Override
        public SendMessageResult startVideoTutorTurn(
                String userId, Long conversationId, String message, String outputLanguage,
                boolean soundEnabled) {
            return startVideoTutorTurn(userId, conversationId, message, outputLanguage,
                    soundEnabled, null, false);
        }

        @Override
        public SendMessageResult startVideoTutorTurn(
                String userId, Long conversationId, String message, String outputLanguage,
                boolean soundEnabled, String teachingStyle, boolean styleChanged) {
            this.lastSoundEnabled = soundEnabled;
            this.lastTeachingStyle = teachingStyle;
            this.lastStyleChanged = styleChanged;
            this.lastUserId = userId;
            this.lastConversationId = conversationId;
            this.lastMessage = message;
            return result;
        }

        @Override
        public SendMessageResult cancelVideoTutorTurn(String userId, Long conversationId, Long sessionId) {
            this.lastUserId = userId;
            this.lastCancelledConversationId = conversationId;
            this.lastCancelledSessionId = sessionId;
            return result;
        }
    }

    @Test
    void cloneInterrupt_bindsNumericCharacterOffsetsAndChecksOwnership() throws Exception {
        when(conversationService.getOwned("user_1", 24L)).thenReturn(mock(VerlaConversation.class));
        when(cloneStore.read(24L)).thenReturn(new CloneLessonStore.State(
                List.of(Map.of("turnId","turn-1234","role","user","text","hi")),
                List.of(Map.of("turnId","turn-1234","seq",0,"commandName","speak","text","hello"))));
        mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/clone/interrupt")
                .requestAttr("clerkUserId","user_1").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"turnId":"turn-1234","applied":[],"spoken":{"0":2}}
                        """)).andExpect(status().isNoContent());
        verify(conversationService).getOwned("user_1",24L);
        verify(cloneStore).save(eq(24L),Mockito.argThat(s -> "he".equals(s.events().get(0).get("text"))));
    }

    @Test
    void completedTurnPassesSavedHistoryToFirstImageFallbackWithoutModelCommand() throws Exception {
        var lesson = mock(VerlaConversation.class);
        when(lesson.getPrimaryIntent()).thenReturn("video_tutor");
        when(lesson.getTitle()).thenReturn("lesson");
        when(conversationService.getOwned("user_1",24L)).thenReturn(lesson);
        when(knowledge.listener(24L,"user_1","zh")).thenReturn(new KnowledgeImageTool.Listener(true, p -> {}));
        when(cloneAgent.isReady()).thenReturn(true);
        var state = new java.util.concurrent.atomic.AtomicReference<>(new CloneLessonStore.State(
                List.of(Map.of("role","assistant","text","first")), List.of()));
        when(cloneStore.read(24L)).thenAnswer(i -> state.get());
        Mockito.doAnswer(i -> { state.set(i.getArgument(1)); return null; }).when(cloneStore).save(eq(24L), any());
        when(cloneAgent.run(any(),any())).thenReturn(
                new VideoTutorCloneAgentService.TurnResult(List.of(),"second","stub",true));
        var turn = mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/clone/turn")
                .requestAttr("clerkUserId","user_1").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"turnId":"turn-second","message":"continue","language":"zh","intent":"CONTINUE"}
                        """)).andExpect(status().isOk()).andReturn();
        turn.getAsyncResult(3000);
        assertThat(state.get().messages()).extracting(m -> m.get("text")).containsExactly("first","continue","second");
        verify(knowledge).ensureFirst(24L,"zh","lesson",state.get().messages());
    }

    @Test
    void interruptStopsInflightWorkerAndAcceptsAnotherTurn() throws Exception {
        when(conversationService.getOwned("user_1", 24L)).thenReturn(mock(VerlaConversation.class));
        when(cloneAgent.isReady()).thenReturn(true);
        var state = new java.util.concurrent.atomic.AtomicReference<>(CloneLessonStore.State.empty());
        when(cloneStore.read(24L)).thenAnswer(invocation -> state.get());
        Mockito.doAnswer(invocation -> {
            state.set(invocation.getArgument(1));
            return null;
        }).when(cloneStore).save(eq(24L), any());
        var started = new java.util.concurrent.CountDownLatch(1);
        var stopped = new java.util.concurrent.CountDownLatch(1);
        when(cloneAgent.run(any(),any())).thenAnswer(invocation -> {
            var input = invocation.getArgument(0,VideoTutorCloneAgentService.TurnInput.class);
            var emit = invocation.getArgument(1,VideoTutorCloneAgentService.CloneEmitter.class);
            if ("START".equals(input.intent())) {
                emit.emit(Map.of("commandName","speak","text","abcdef"));
                started.countDown();
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    stopped.countDown();
                    throw new java.util.concurrent.CancellationException();
                }
            } else {
                assertThat(input.intent()).isEqualTo("POINTING");
                assertThat(input.transcript()).contains("abc","eq1").doesNotContain("abcdef");
                emit.emit(Map.of("commandName","speak","text","next"));
            }
            return new VideoTutorCloneAgentService.TurnResult(List.of(),"next","stub", true);
        });
        var first = mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/clone/turn")
                .requestAttr("clerkUserId","user_1").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"turnId":"turn-first","message":"lesson"}
                        """)).andReturn();
        assertThat(started.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/clone/interrupt")
                .requestAttr("clerkUserId","user_1").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"turnId":"turn-first","applied":[],"spoken":{"0":3}}
                        """)).andExpect(status().isNoContent());
        assertThat(stopped.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var second = mockMvc.perform(post("/v1/verla/conversations/24/video-tutor/clone/turn")
                .requestAttr("clerkUserId","user_1").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"turnId":"turn-next","message":"why","intent":"POINTING","boardContext":"eq1"}
                        """)).andExpect(status().isOk()).andReturn();
        first.getAsyncResult(3000);
        second.getAsyncResult(3000);
        assertThat(state.get().events()).extracting(e -> e.get("text")).containsExactly("abc","next");
    }
}
