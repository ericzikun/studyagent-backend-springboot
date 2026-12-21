package com.studyagent.service.application.verla.clone;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class LayeredDiagramTest {
    @Test void fanOutAndJoinShareNodesAndPreserveAllEdges() {
        String svg = CloneDiagramRenderer.flow("层级图：输入→清洗→汇总；输入→分类→汇总；输入→汇总");
        assertThat(svg).contains("data-layout=\"layers\"").containsOnlyOnce(">输入<")
                .containsOnlyOnce(">汇总<").contains(">清洗<",">分类<");
        assertThat(svg.split("marker-end=").length - 1).isEqualTo(5);
    }

    @Test void wrapsLongLabelsAndEscapesData() {
        String svg = LayeredDiagram.render("A&B→并行处理多种输入；A&B→第二步；A&B→第三步");
        assertThat(svg).contains("A&amp;B").doesNotContain("并行处理多种输入");
        assertThat(svg.split("<text ").length - 1).isGreaterThan(4);
    }

    @Test void unsupportedTopologyGoesToFallbackInsteadOfDroppingContent() {
        for (String path : new String[]{"A→B→A","A→→C","A→B；A→C；A→D；A→E","A→B→C→D→E→F→G","A；B"})
            assertThat(LayeredDiagram.render(path)).isEmpty();
    }
}
