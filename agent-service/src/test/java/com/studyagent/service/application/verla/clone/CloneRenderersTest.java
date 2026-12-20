package com.studyagent.service.application.verla.clone;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CloneRenderersTest {

    @Test
    void fixedLayoutsAreCompleteAndEscapeAllLabels() throws Exception {
        var parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder();
        for (String prompt : java.util.List.of(
                "闭环图：输入｜检查｜够了吗｜否｜查工具｜反馈｜是｜回答｜结束",
                "对比图：A&B｜左｜a｜b｜<c>｜d｜右｜e｜f｜g｜h",
                "策略图：记忆｜窗口｜最近｜摘要｜要点｜检索｜相关｜可组合｜决策｜保留目标")) {
            String svg = CloneDiagramRenderer.flow(prompt);
            assertThat(svg).contains("lesson-flow", "system-ui").doesNotContain("<c>");
            var doc = parser.parse(new org.xml.sax.InputSource(new java.io.StringReader(svg)));
            assertThat(doc.getElementsByTagName("text").getLength()).isEqualTo(prompt.split("｜").length);
            assertThat(CloneDiagramRenderer.flow(prompt + "｜多余")).isEmpty();
        }
        assertThat(CloneDiagramRenderer.flow("闭环图：一二三四五六七｜检查｜够了吗｜否｜查工具｜反馈｜是｜回答｜结束")).isEmpty();
        assertThat(CloneDiagramRenderer.flow("策略图：记忆｜窗口｜最近｜摘要｜要点｜检索｜相关｜可组合｜决策｜")).isEmpty();
    }

    @Test
    void routeFeedbackOutsideAndKeepDistinctNodes() {
        String svg = CloneDiagramRenderer.flow("流程图：用户目标→模型判断→调用工具→观察结果→模型判断");
        assertThat(svg).contains("lesson-flow", "H390", "观察结果").containsOnlyOnce("模型判断");
        assertThat(CloneDiagramRenderer.flow("流程图：A&B→C")).contains("A&amp;B").doesNotContain("H390");
        assertThat(CloneDiagramRenderer.flow("流程图：输入→→输出")).isEmpty();
        assertThat(CloneDiagramRenderer.flow("流程图：判断→判断")).isEmpty();
        assertThat(CloneDiagramRenderer.flow("画一张树状图")).isEmpty();
    }

    @Test
    void decisionKeepsBothConditionsAndOutcomes() {
        String diagram = CloneDiagramRenderer.flow("判断图：有雨吗？｜是｜带伞｜否｜不用带伞");
        assertThat(diagram).contains("有雨吗？", ">是<", ">带伞<", ">否<", ">不用带伞<");
        assertThat(CloneDiagramRenderer.flow("判断图：有雨吗？｜是｜带伞")).isEmpty();
    }

    @Test
    void warmPaperKeepsPenMarksBehindTextAndPreservesCoordinates() {
        JsonObject input = JsonParser.parseString("""
                {"items":[{"type":"label","x":90,"y":50,"text":"5","mark":"circle"},
                  {"type":"label","x":180,"y":100,"text":"a < b","mark":"marker","color":"blue"}]}
                """).getAsJsonObject();
        String svg = CloneDiagramRenderer.renderScene(input);
        assertThat(svg).contains("Kaiti SC", "#30394B", "#2852AC", "#AB432D", "#FBE39A")
                .containsPattern("<text x=\"90[.0]*\" y=\"50[.0]*\"")
                .containsSubsequence("<ellipse", ">5</text>", "#FBE39A", ">a &lt; b</text>");
    }

    @Test
    void washStaysBehindEdgesAndMathFitsOnOneLine() {
        JsonObject input = JsonParser.parseString("""
                {"items":[{"type":"line","x1":20,"y1":50,"x2":120,"y2":50},
                  {"type":"wash","x":20,"y":50,"x1":120,"y1":50,"x2":20,"y2":150,"radius":60,"color":"blue"},
                  {"type":"box","w":90,"text":"Σ + b"}]}
                """).getAsJsonObject();
        assertThat(CloneDiagramRenderer.renderScene(input))
                .containsSubsequence("#DFE8FA", " A60", "<line", ">Σ + b</text>");
    }

    @Test
    void graphRendersAxesCurveAndPoints() {
        JsonObject spec = JsonParser.parseString("""
                {"functions":[{"expr":"x^2","label":"y=x^2"}],
                 "domain":[-3,3],"points":[{"x":1,"y":1,"label":"A"}],
                 "xLabel":"x","yLabel":"y"}
                """).getAsJsonObject();
        String svg = CloneGraphRenderer.render(spec, 440, 330);
        assertThat(svg).contains("data-name=\"coordinate-plane\"", "#2852AC", "#AB432D", "#E9E2D0");
        assertThat(svg).contains("<path");
        assertThat(svg).contains(">A</text>");
        assertThat(svg).doesNotContain("NaN");
    }

    @Test
    void graphSupportsImplicitMultiplicationAndUnicodePower() {
        JsonObject spec = JsonParser.parseString("""
                {"functions":[{"expr":"2x²+sin(x)","label":"f"}],"domain":[-2,2]}
                """).getAsJsonObject();
        String svg = CloneGraphRenderer.render(spec, 440, 330);
        assertThat(svg).doesNotContain("NaN");
        assertThat(svg).contains("<path");
    }

    @Test
    void sceneRendersBoxesArrowsAndLabels() {
        JsonObject scene = JsonParser.parseString("""
                {"title":"RAG","items":[
                  {"type":"box","x":30,"y":120,"w":120,"h":60,"text":"提问","color":"blue"},
                  {"type":"arrow","x1":150,"y1":150,"x2":250,"y2":150,"label":"检索","color":"purple"},
                  {"type":"circle","cx":300,"cy":150,"r":40,"text":"答案","color":"green"}
                ]}
                """).getAsJsonObject();
        String svg = CloneDiagramRenderer.renderScene(scene);
        assertThat(svg).contains("data-name=\"scene-diagram\"");
        assertThat(svg).contains(">提问</text>");
        assertThat(svg).contains(">检索</text>");
        assertThat(svg).contains(">答案</text>");
    }

    @Test
    void fullCanvasFrameIsStrippedAndUnsafeSvgRejected() {
        String framed = "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 440 330\">"
                + "<rect x=\"0\" y=\"0\" width=\"440\" height=\"330\" fill=\"#fff\"/>"
                + "<circle cx=\"220\" cy=\"165\" r=\"40\"/></svg>";
        String stripped = CloneDiagramRenderer.stripFullCanvasFrames(framed);
        assertThat(stripped).doesNotContain("width=\"440\" height=\"330\"");
        assertThat(stripped).contains("<circle");
        assertThat(CloneDiagramRenderer.valid(framed)).isTrue();
        assertThat(CloneDiagramRenderer.valid("<svg><script>alert(1)</script></svg>")).isFalse();
    }

    @Test
    void extractsJsonObjectFromFencedResponse() throws Exception {
        JsonObject obj = CloneLlmClient.extractJsonObject("```json\n{\"items\":[{\"type\":\"box\"}]}\n```");
        assertThat(obj.getAsJsonArray("items")).hasSize(1);
    }
}
