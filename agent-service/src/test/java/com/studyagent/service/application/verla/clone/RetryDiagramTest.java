package com.studyagent.service.application.verla.clone;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class RetryDiagramTest {
    private static final String PROMPT = "复检图：运行测试｜核对结果｜通过了吗？｜否｜修改代码｜是｜结束";

    private static String legacy() {
        StringBuilder svg = new StringBuilder("<svg><path marker-end=\"url(#a)\"/>");
        int[][] centers = {{190,42},{190,122},{190,202},{365,202},{365,282},{190,282}};
        for (int[] c : centers) svg.append("<rect x=\"%d\" y=\"%d\" width=\"160\" height=\"44\"/>"
                .formatted(c[0]-80, c[1]-22));
        String[] captions = {"运行测试","核对结果","通过了吗？","否","修改代码","通过了吗？","否","是","结束","是"};
        int[] box = {0,1,2,-1,3,4,-1,-1,5,-1};
        for (int i=0; i<box.length; i++) {
            int[] c = box[i] < 0 ? new int[]{250,245} : centers[box[i]];
            svg.append("<text x=\"%d\" y=\"%d\">%s</text>".formatted(c[0],c[1]+6,captions[i]));
        }
        return svg.append("</svg>").toString();
    }

    @Test void oneDecisionAndOneExitForLiveAndReplayedDiagrams() {
        String layout = CloneDiagramRenderer.flow(PROMPT);
        assertThat(layout).containsOnlyOnce("通过了吗？").containsOnlyOnce(">是<").containsOnlyOnce(">否<")
                .contains("data-layout=\"retry\"", "修改代码", "结束");
        Map<String,Object> event = Map.of("commandName","draw","svg",legacy(),"url","old");
        var state = new CloneLessonStore.State(List.of(), List.of(event));
        assertThat(state.playbackEvents().get(0)).containsEntry("svg",layout).doesNotContainKey("url");
        assertThat(state.events().get(0)).containsEntry("svg",legacy()).containsEntry("url","old");
        assertThat(RetryDiagram.reflow(layout)).isEqualTo(layout);
    }

    @Test void leaveOtherQuestionsAndOtherTopologiesAlone() {
        for (String other : List.of(legacy().replaceFirst("通过了吗", "需要检查吗"),
                legacy().replaceFirst("否","未知"), legacy().replace("285","95"),
                "<!DOCTYPE svg>" + legacy(), legacy().replace("</svg>", ""))) {
            assertThat(RetryDiagram.reflow(other)).isEqualTo(other);
        }
    }

    @Test void rejectAmbiguousOrOverflowingLabelsAndEscapeMarkup() {
        assertThat(CloneDiagramRenderer.flow(PROMPT.replace("否","是"))).isEmpty();
        assertThat(CloneDiagramRenderer.flow(PROMPT.replace("否","非常非常非常长"))).isEmpty();
        assertThat(CloneDiagramRenderer.flow(PROMPT.replace("修改代码","A<B&C"))).contains("A&lt;B&amp;C");
    }
}
