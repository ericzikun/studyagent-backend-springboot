package com.studyagent.service.application.verla.clone;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CloneFollowupTest {
    @Test void partialQuestionHasNoLectureQuotaAndKeepsAnchor() throws Exception {
        var llm = mock(CloneLlmClient.class);
        var provider = new CloneLlmClient.Provider("test", "", "", "");
        when(llm.providers()).thenReturn(List.of(provider));
        when(llm.streamChat(eq(provider),any(),any())).thenAnswer(invocation -> {
            List<Map<String,String>> messages = invocation.getArgument(1);
            assertThat(messages.get(0).get("content")).doesNotContain("8-10").contains("首句直接回答");
            assertThat(messages.get(0).get("content")).contains("针对所指元素");
            assertThat(messages.get(1).get("content")).contains("eq1");
            assertThat(messages.get(messages.size()-1)).isEqualTo(Map.of("role","user","content","为什么"));
            Consumer<String> stream = invocation.getArgument(2);
            stream.accept("""
                    {"commandName":"speak","text":"因为系数是二"}
                    {"commandName":"highlight","targetElementId":"eq1","anchor":"系数","textToMatch":"2"}
                    """);
            return provider;
        });
        var agent = new VideoTutorCloneAgentService(new VideoTutorCloneProperties(),llm,mock(CloneAssetStore.class));
        var input = new VideoTutorCloneAgentService.TurnInput(1L,"方程","为什么","zh","guided","eq1","POINTING");
        var result = agent.run(input, e -> {});
        assertThat(result.commands()).hasSize(2);
        assertThat(result.commands().get(1)).containsEntry("anchor","系数");
    }

    @Test void latestQuestionStaysLastEvenWithAnOldQuestionAndASelectedFormula() throws Exception {
        var llm = mock(CloneLlmClient.class);
        var provider = new CloneLlmClient.Provider("test", "", "", "");
        when(llm.providers()).thenReturn(List.of(provider));
        String typed = "不要继续原题，改讲一下什么是光合作用";
        when(llm.streamChat(eq(provider),any(),any())).thenAnswer(invocation -> {
            List<Map<String,String>> messages = invocation.getArgument(1);
            assertThat(messages.get(1).get("content")).contains("方程","eq2","等于几").doesNotContain(typed);
            assertThat(messages.get(messages.size()-1)).isEqualTo(Map.of("role","user","content",typed));
            Consumer<String> stream = invocation.getArgument(2);
            stream.accept("""
                    {"commandName":"speak","text":"光合作用是植物利用光能制造有机物的过程。"}
                    """);
            return provider;
        });
        var agent = new VideoTutorCloneAgentService(new VideoTutorCloneProperties(),llm,mock(CloneAssetStore.class));
        var input = new VideoTutorCloneAgentService.TurnInput(1L,"方程",typed,"zh","guided",
                "老师：十减四等于几？ 选中 eq2","CONTINUE");
        assertThat(agent.run(input, e -> {}).assistantText()).startsWith("光合作用");
    }

    @Test void continueUsesPreviousPreviewAndKeepsClosingGuidanceConditional() throws Exception {
        var llm = mock(CloneLlmClient.class);
        var provider = new CloneLlmClient.Provider("test", "", "", "");
        when(llm.providers()).thenReturn(List.of(provider));
        when(llm.streamChat(eq(provider),any(),any())).thenAnswer(invocation -> {
            List<Map<String,String>> messages = invocation.getArgument(1);
            assertThat(messages.get(0).get("content")).contains("兑现上一轮预告", "具体知识点",
                    "停下来等回答", "不追加预告", "本节目标已完成", "不透露答案", "跳过此题", "结构化板书");
            assertThat(messages.get(1).get("content")).contains("下一步看观察结果");
            assertThat(messages.get(2).get("content")).isEqualTo("继续讲下一步。");
            Consumer<String> stream = invocation.getArgument(2);
            stream.accept("""
                    {"commandName":"speak","text":"观察结果会进入下一轮的上下文。"}
                    """);
            return provider;
        });
        var agent = new VideoTutorCloneAgentService(new VideoTutorCloneProperties(),llm,mock(CloneAssetStore.class));
        var input = new VideoTutorCloneAgentService.TurnInput(1L,"Agent","继续讲下一步。","zh","guided",
                "老师：下一步看观察结果。","CONTINUE");
        assertThat(agent.run(input, e -> {}).assistantText()).contains("观察结果");
    }

    @Test void invalidModelOutputNeverStartsUnrelatedDemoLesson() throws Exception {
        var llm = mock(CloneLlmClient.class);
        var provider = new CloneLlmClient.Provider("test", "", "", "");
        when(llm.providers()).thenReturn(List.of(provider));
        when(llm.streamChat(eq(provider),any(),any())).thenAnswer(invocation -> {
            Consumer<String> stream = invocation.getArgument(2);
            stream.accept("invalid output");
            return provider;
        });
        var agent = new VideoTutorCloneAgentService(new VideoTutorCloneProperties(),llm,mock(CloneAssetStore.class));
        var lines = new java.util.ArrayList<Map<String,Object>>();
        var input = new VideoTutorCloneAgentService.TurnInput(1L,"方程","新问题","zh","guided","","FOLLOW_UP");
        var result = agent.run(input, lines::add);
        assertThat(result.commands()).isEmpty();
        assertThat(result.assistantText()).isEmpty();
        assertThat(lines).anyMatch(line -> "error".equals(line.get("_meta")));
    }
}
