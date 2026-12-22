package com.studyagent.service.application.verla.clone;

import org.junit.jupiter.api.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class KnowledgeImageToolTest {
    private final KnowledgeImageStore store = mock(KnowledgeImageStore.class);
    private final KnowledgeImageProvider provider = mock(KnowledgeImageProvider.class);
    private final AtomicReference<KnowledgeImageTool.State> state = new AtomicReference<>(KnowledgeImageTool.State.empty());
    private final VideoTutorCloneAgentService planner = mock(VideoTutorCloneAgentService.class);
    private final KnowledgeDiagram diagram = new KnowledgeDiagram("hierarchy","树结构",List.of("根","叶"),
            List.of(new KnowledgeDiagram.Relation(1,2,"包含")),"从根到叶");
    private final KnowledgeImageTool tool = new KnowledgeImageTool(provider, store, planner, "test", 2);
    private final List<Map<String,Object>> messages = List.of(Map.of("role","assistant","text","facts"),
            Map.of("role","user","text","private"));
    private final KnowledgeImageTool.Proposal plan = new KnowledgeImageTool.Proposal("tree",
            List.of("root","left","right","leaf"),true,true,false,false,false);

    @Test void testSiteOnlyDefaultsAndExplicitOverrides() {
        assertThat(KnowledgeImageProvider.enabled("auto", "https://test.verla.io/")).isTrue();
        assertThat(KnowledgeImageProvider.enabled("auto", "https://verla.io")).isFalse();
        assertThat(KnowledgeImageProvider.enabled("auto", "https://test.verla.io.example.com")).isFalse();
        assertThat(KnowledgeImageProvider.enabled("false", "https://test.verla.io")).isFalse();
        when(provider.defaultUsers()).thenReturn("*");
        var defaults = new KnowledgeImageTool(provider, store, planner, "default", 2);
        try {
            assertThat(defaults.read(1L, "other").available()).isTrue();
            assertThat(defaults.read(1L, "other").automatic()).isTrue();
            assertThat(defaults.read(1L, "").available()).isFalse();
        } finally { defaults.destroy(); }
    }

    @BeforeEach void setup() throws Exception {
        when(planner.planKnowledge(any(),any(),any())).thenReturn(diagram);
        when(provider.available()).thenReturn(true);
        when(provider.sign("url")).thenReturn("signed");
        when(store.read(1L)).thenAnswer(i -> state.get());
        when(store.change(eq(1L),any())).thenAnswer(i -> {
            UnaryOperator<KnowledgeImageTool.State> op = i.getArgument(1);
            return state.updateAndGet(op);
        });
    }
    @Test void originalOnlyReadsCompletedLessonObjectsEvenAfterOptOut() {
        String key = "studyagent/video_tutor/knowledge/first.png";
        var entries = List.of(
                new KnowledgeImageTool.Entry(new KnowledgeImageTool.Image("first","a","ready",key,1,true), List.of(),""),
                new KnowledgeImageTool.Entry(new KnowledgeImageTool.Image("other","b","ready",key,2,true), List.of(),""),
                new KnowledgeImageTool.Entry(new KnowledgeImageTool.Image("wait","c","pending",null,3,true), List.of(),""));
        state.set(new KnowledgeImageTool.State(false,entries,null));
        when(store.read(2L)).thenReturn(KnowledgeImageTool.State.empty());
        when(provider.available()).thenReturn(false);
        when(provider.original(key)).thenReturn(new byte[]{1,2});
        assertThat(tool.original(2L,"first")).isEmpty();
        assertThat(tool.original(1L,"other")).isEmpty();
        assertThat(tool.original(1L,"wait")).isEmpty();
        assertThat(tool.original(1L,"first").orElseThrow().mime()).isEqualTo("image/png");
        verify(provider, times(1)).original(anyString());
    }

    @AfterEach void stop() { tool.destroy(); }

    @Test void optOutRechecksAlreadyIssuedListenerAndManualStillWorks() throws Exception {
        assertThat(tool.listener(1L,"other","zh")).isNull();
        var callback = tool.listener(1L,"test","zh");
        tool.toggle(1L,"test",false);
        callback.accept(plan);
        assertThat(state.get().items()).isEmpty();
        assertThat(tool.listener(1L,"test","zh")).isNull();
        when(provider.generate(any(),eq(diagram),eq("facts\n"),eq("zh"))).thenReturn("url");
        tool.manual(1L,"test","zh","tree",messages);
        awaitStatus("ready");
        assertThat(tool.manual(1L,"test","zh","tree",messages).remaining()).isEqualTo(2);
        when(provider.available()).thenReturn(false);
        assertThat(tool.read(1L,"test").items().get(0).url()).isEqualTo("signed");
        verify(provider,times(1)).generate(any(),any(),any(),any());
    }

    @Test void firstComplexModuleBypassesScoreEvenWithSvgButNextOneNeedsScore() throws Exception {
        when(provider.generate(any(),any(),any(),any())).thenReturn("url");
        var listener = tool.listener(1L,"test","zh");
        assertThat(listener.first()).isTrue();
        listener.accept(new KnowledgeImageTool.Proposal("intro",List.of("A","a","b"),true,true,false,false,true));
        assertThat(state.get().items()).isEmpty();
        listener.accept(new KnowledgeImageTool.Proposal("QKV",List.of("query","key","value"),true,true,false,false,true));
        awaitStatus("ready");
        assertThat(tool.listener(1L,"test","zh").first()).isFalse();
        var old = new KnowledgeImageTool.Image("old","QKV","ready","url",1,true);
        state.set(new KnowledgeImageTool.State(true,List.of(new KnowledgeImageTool.Entry(old,List.of(),null)),null));
        listener.accept(new KnowledgeImageTool.Proposal("heads",List.of("split","compute","merge"),true,true,false,false,false));
        assertThat(tool.read(1L,"test").suggestion()).isEqualTo("heads");
        assertThat(state.get().items()).hasSize(1);
        listener.accept(plan);
        awaitStatus("ready");
        assertThat(state.get().count(true)).isEqualTo(2);
    }

    @Test void fallbackUsesTwoCompletedTeacherTurnsAndOnlyReservesFirstSlot() throws Exception {
        var history = new ArrayList<>(messages);
        history.add(Map.of("role","assistant","text","partial","interrupted",true));
        history.add(Map.of("role","assistant","text","error","incomplete",true));
        tool.ensureFirst(1L,"zh","lesson",history);
        assertThat(state.get().items()).isEmpty();
        history.add(Map.of("role","assistant","text","second"));
        when(provider.generate(any(),eq(diagram),eq("facts\nsecond"),eq("zh"))).thenReturn("url");
        tool.ensureFirst(1L,"zh","lesson",history);
        tool.ensureFirst(1L,"zh","lesson",history);
        awaitStatus("ready");
        tool.ensureFirst(1L,"zh","lesson",history);
        assertThat(state.get().count(true)).isOne();
        assertThat(tool.listener(1L,"test","zh").diagrams()).containsExactly(diagram);
        assertThat(tool.read(1L,"test").remaining()).isEqualTo(3);
        verify(provider,times(1)).generate(any(),any(),any(),any());
    }

    @Test void fallbackRespectsOptOutManualImagesAndLaterScoring() throws Exception {
        var history = new ArrayList<>(messages);
        history.add(Map.of("role","assistant","text","second"));
        tool.toggle(1L,"test",false);
        tool.ensureFirst(1L,"zh","lesson",history);
        assertThat(state.get().items()).isEmpty();
        when(provider.generate(any(),any(),any(),any())).thenReturn("url");
        tool.manual(1L,"test","zh","lesson",history);
        awaitStatus("ready");
        tool.toggle(1L,"test",true);
        tool.ensureFirst(1L,"zh","lesson",history);
        assertThat(state.get().count(true)).isZero();
        verify(provider,times(1)).generate(any(),any(),any(),any());
    }

    @Test void slowImageIsIndependentAndNoOverlap() throws Exception {
        var release = new CountDownLatch(1);
        when(provider.generate(any(),any(),any(),any())).thenAnswer(i -> {
            if (!release.await(3, TimeUnit.SECONDS)) throw new TimeoutException();
            return "url";
        });
        var listener = tool.listener(1L,"test","zh");
        listener.accept(plan);
        assertThat(tool.manual(1L,"test","zh","tree",messages).remaining()).isEqualTo(3);
        awaitStatus("pending");
        verify(provider,timeout(1200)).generate(any(),eq(diagram),any(),any());
        assertThat(tool.read(1L,"test").items().get(0).diagram()).isEqualTo(diagram);
        assertThat(tool.listener(1L,"test","zh")).isNull();
        release.countDown();
        awaitStatus("ready");
        listener.accept(plan);
        listener.accept(new KnowledgeImageTool.Proposal("other",List.of("a","b","c","d"),true,true,true,true,false));
        assertThat(tool.read(1L,"test").suggestion()).isEqualTo("other");
        verify(provider,times(1)).generate(any(),any(),any(),any());
    }

    @Test void suggestionAndFailedManualDoNotSpendQuota() throws Exception {
        tool.listener(1L,"test","zh").accept(new KnowledgeImageTool.Proposal("tree",plan.points(),
                false,true,false,false,false));
        assertThat(tool.read(1L,"test").suggestion()).isEqualTo("tree");
        when(provider.generate(any(),any(),any(),any())).thenThrow(new TimeoutException());
        tool.manual(1L,"test","zh","tree",messages);
        awaitStatus("failed");
        assertThat(tool.read(1L,"test").remaining()).isEqualTo(3);
    }

    @Test void expiredTaskReleasesSlotAndDoesNotReplaceNewTask() {
        var image = new KnowledgeImageTool.Image("id","topic","pending",null,1,true);
        state.set(new KnowledgeImageTool.State(true,List.of(new KnowledgeImageTool.Entry(image,List.of(),null)),null));
        assertThat(tool.read(1L,"test").items().get(0).status()).isEqualTo("failed");
        assertThat(state.get().count(true)).isZero();
    }

    @Test void distinctAutoAndManualLimitsHoldEvenForDifferentTopics() throws Exception {
        var entries = new ArrayList<KnowledgeImageTool.Entry>();
        for (int i = 0; i < 5; i++) {
            var image = new KnowledgeImageTool.Image("img"+i, "topic"+i, "ready","url",1,i < 2);
            entries.add(new KnowledgeImageTool.Entry(image,List.of(),null));
        }
        state.set(new KnowledgeImageTool.State(true,entries,null));
        tool.listener(1L,"test","zh").accept(plan);
        assertThat(tool.manual(1L,"test","zh","tree",messages).remaining()).isZero();
        assertThat(state.get().items()).hasSize(5);
        verify(provider,never()).generate(any(),any(),any(),any());
    }

    @Test void acceptsEmbeddedImageOnly() {
        var img = KnowledgeImageProvider.decode("""
                {"choices":[{"message":{"images":[{"image_url":{"url":"data:image/png;base64,iVBORw0KGgoAAAANSUhEUg=="}}]}}]}
                """);
        assertThat(img.extension()).isEqualTo("png");
        assertThatThrownBy(() -> KnowledgeImageProvider.decode("""
                {"choices":[{"message":{"content":"https://example.com/image"}}]}
                """)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void continuationRequestsFirstModuleOnlyUntilImageExists() throws Exception {
        var llm = mock(CloneLlmClient.class);
        var model = new CloneLlmClient.Provider("test","","","");
        when(llm.providers()).thenReturn(List.of(model));
        var prompts = new ArrayList<String>();
        when(llm.streamChat(eq(model),any(),any())).thenAnswer(i -> {
            List<Map<String,String>> messages = i.getArgument(1);
            prompts.add(messages.get(0).get("content"));
            Consumer<String> stream = i.getArgument(2);
            stream.accept("{\"commandName\":\"speak\",\"text\":\"next\"}\n");
            return model;
        });
        var agent = new VideoTutorCloneAgentService(new VideoTutorCloneProperties(),llm,mock(CloneAssetStore.class));
        when(provider.generate(any(),any(),any(),any())).thenReturn("url");
        for (int i = 0; i < 2; i++) {
            var listener = tool.listener(1L,"test","zh");
            agent.run(new VideoTutorCloneAgentService.TurnInput(1L,"tree","继续","zh","guided","root","CONTINUE",listener), e -> {});
            if (i == 0) {
                listener.accept(plan);
                awaitStatus("ready");
            }
        }
        assertThat(prompts.get(0)).contains("首个模块有三条明确事实");
        assertThat(prompts.get(1)).contains("已有知识图").doesNotContain("首个模块有三条明确事实");
    }

    @Test void agentRetriesInvalidRelationAndReturnsTypedPlan() throws Exception {
        var llm = mock(CloneLlmClient.class);
        var model = new CloneLlmClient.Provider("test","","","");
        when(llm.providers()).thenReturn(List.of(model));
        var valid = new com.google.gson.Gson().toJsonTree(diagram).getAsJsonObject();
        var invalid = valid.deepCopy();
        invalid.getAsJsonArray("relations").get(0).getAsJsonObject().addProperty("to", 3);
        when(llm.chatJson(eq(model),any(),anyDouble(),anyInt(),anyInt())).thenReturn(invalid,valid);
        var agent = new VideoTutorCloneAgentService(new VideoTutorCloneProperties(),llm,mock(CloneAssetStore.class));
        assertThat(agent.planKnowledge("tree","facts","zh")).isEqualTo(diagram);
        verify(llm,times(2)).chatJson(eq(model),any(),anyDouble(),anyInt(),anyInt());
    }

    @Test void readyPlanSurvivesStorageAndOptOutAndGuidesNextTurnWithoutImageUrl() throws Exception {
        when(provider.generate(any(),eq(diagram),any(),any())).thenReturn("url");
        tool.listener(1L,"test","zh").accept(plan);
        awaitStatus("ready");
        verify(planner).planKnowledge("tree",String.join("\n",plan.points()),"zh");
        var gson = new com.google.gson.Gson();
        state.set(gson.fromJson(gson.toJson(state.get()),KnowledgeImageTool.State.class));
        assertThat(tool.read(1L,"test").items().get(0).diagram()).isEqualTo(diagram);
        tool.toggle(1L,"test",false);
        var listener = tool.listener(1L,"test","zh");
        assertThat(listener.canGenerate()).isFalse();
        var llm = mock(CloneLlmClient.class);
        var model = new CloneLlmClient.Provider("test","","","");
        when(llm.providers()).thenReturn(List.of(model));
        when(llm.streamChat(eq(model),any(),any())).thenAnswer(i -> {
            List<Map<String,String>> request = i.getArgument(1);
            assertThat(request.get(0).get("content")).doesNotContain("generate_knowledge_image");
            assertThat(request.get(1).get("content")).contains(gson.toJson(diagram)).doesNotContain("signed","url");
            Consumer<String> stream = i.getArgument(2);
            stream.accept("{\"commandName\":\"speak\",\"text\":\"根包含叶\"}\n");
            return model;
        });
        var agent = new VideoTutorCloneAgentService(new VideoTutorCloneProperties(),llm,mock(CloneAssetStore.class));
        var input = new VideoTutorCloneAgentService.TurnInput(1L,"tree","图里讲了什么","zh","guided","","FOLLOW_UP",listener);
        assertThat(agent.run(input,e -> {}).assistantText()).contains("根包含叶");
    }

    @Test void failedRenderNeverEntersContext() throws Exception {
        when(provider.generate(any(),any(),any(),any())).thenThrow(new TimeoutException());
        tool.listener(1L,"test","zh").accept(plan);
        awaitStatus("failed");
        assertThat(tool.read(1L,"test").items().get(0).diagram()).isNull();
        assertThat(tool.listener(1L,"test","zh").diagrams()).isEmpty();
    }

    @Test void opensDuringStreamOnceWithFactsButNotTitleOrRoute() throws Exception {
        var llm = mock(CloneLlmClient.class);
        var model = new CloneLlmClient.Provider("test","","","");
        when(llm.providers()).thenReturn(List.of(model));
        var plans = new ArrayList<KnowledgeImageTool.Proposal>();
        when(llm.streamChat(eq(model),any(),any())).thenAnswer(i -> {
            Consumer<String> stream = i.getArgument(2);
            stream.accept("""
                    {"commandName":"speak","text":"Query describes the question."}
                    {"commandName":"write_text","text":"<h1>Attention</h1>"}
                    {"commandName":"write_text","text":"今日路线：Q K V"}
                    {"commandName":"speak","text":"Key describes the label."}
                    """);
            assertThat(plans).isEmpty();
            stream.accept("""
                    {"commandName":"write_text","text":"Match query and key"}
                    {"commandName":"write_text","text":"Weight the values"}
                    """);
            assertThat(plans).hasSize(1);
            stream.accept("""
                    {"commandName":"generate_knowledge_image","topic":"duplicate","points":["a","b","c"]}
                    {"commandName":"speak","text":"Now try it."}
                    """);
            return model;
        });
        var agent = new VideoTutorCloneAgentService(new VideoTutorCloneProperties(),llm,mock(CloneAssetStore.class));
        var input = new VideoTutorCloneAgentService.TurnInput(1L,"Attention","teach","en","guided","","START",
                new KnowledgeImageTool.Listener(true, plans::add));
        assertThat(agent.run(input,e -> {}).assistantText()).contains("Now try");
        assertThat(plans).hasSize(1);
        assertThat(plans.get(0).points()).hasSize(4);
    }

    @Test void oneSpokenExplanationAndThreeBoardFactsAlsoStartDuringOpening() throws Exception {
        var llm = mock(CloneLlmClient.class);
        var model = new CloneLlmClient.Provider("test","","","");
        when(llm.providers()).thenReturn(List.of(model));
        var plans = new ArrayList<KnowledgeImageTool.Proposal>();
        when(llm.streamChat(eq(model),any(),any())).thenAnswer(i -> {
            Consumer<String> stream = i.getArgument(2);
            stream.accept("""
                    {"commandName":"speak","text":"Q 和 K 打分后，用权重汇总 V。"}
                    {"commandName":"write_text","text":"<h1>Attention</h1>"}
                    {"commandName":"write_text","text":"<b>今日路线</b><br>打分与求和"}
                    {"commandName":"write_text","text":"Q 是问题，K 是标签，V 是内容"}
                    {"commandName":"write_latex","latex":"s_i = q K_i"}
                    """);
            assertThat(plans).isEmpty();
            stream.accept("""
                    {"commandName":"write_latex","latex":"a_i = softmax(s_i)"}
                    """);
            assertThat(plans).hasSize(1);
            stream.accept("""
                    {"commandName":"write_latex","latex":"y = a V"}
                    """);
            return model;
        });
        var agent = new VideoTutorCloneAgentService(new VideoTutorCloneProperties(),llm,mock(CloneAssetStore.class));
        agent.run(new VideoTutorCloneAgentService.TurnInput(1L,"Attention","teach","zh","guided","","START",
                new KnowledgeImageTool.Listener(true, plans::add)),e -> {});
        assertThat(plans).hasSize(1);
    }

    @Test void internalToolDoesNotEnterReplayOrStopSpeech() throws Exception {
        var llm = mock(CloneLlmClient.class);
        var model = new CloneLlmClient.Provider("test","","","");
        when(llm.providers()).thenReturn(List.of(model));
        when(llm.streamChat(eq(model),any(),any())).thenAnswer(i -> {
            Consumer<String> stream = i.getArgument(2);
            stream.accept("""
                    {"commandName":"speak","text":"first"}
                    {"commandName":"generate_knowledge_image","topic":"tree","points":["a","b","c"]}
                    {"commandName":"generate_knowledge_image","topic":"extra","points":["a","b","c"]}
                    {"commandName":"speak","text":"second"}
                    """);
            return model;
        });
        var agent = new VideoTutorCloneAgentService(new VideoTutorCloneProperties(),llm,mock(CloneAssetStore.class));
        var plans = new ArrayList<KnowledgeImageTool.Proposal>();
        var input = new VideoTutorCloneAgentService.TurnInput(1L,"tree","why","en","guided","","QUESTION",new KnowledgeImageTool.Listener(true, plans::add));
        var result = agent.run(input, e -> {});
        assertThat(result.completed()).isTrue();
        assertThat(result.commands()).hasSize(2);
        assertThat(plans).extracting(KnowledgeImageTool.Proposal::topic).containsExactly("tree");
    }

    private void awaitStatus(String status) throws InterruptedException {
        for (int i = 0; i < 150; i++) {
            if (tool.read(1L,"test").items().get(0).status().equals(status)) return;
            Thread.sleep(10);
        }
        fail("Expected " + status);
    }
}
