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
            assertThat(messages.get(1).get("content")).contains("针对所指元素","eq1");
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
}
