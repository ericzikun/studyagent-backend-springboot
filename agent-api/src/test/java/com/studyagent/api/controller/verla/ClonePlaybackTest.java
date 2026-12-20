package com.studyagent.api.controller.verla;

import com.studyagent.service.application.verla.clone.CloneLessonStore.State;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.CancellationException;
import static org.assertj.core.api.Assertions.*;

class ClonePlaybackTest {
    private static final String ID = "turn-1234";
    private final CloneRuns runs = new CloneRuns();

    @Test void interruptionKeepsOnlyPresentedContentAndPreservesEarlierTurns() {
        var run = runs.begin(1L, ID);
        run.record(Map.of("_meta","planning"));
        run.record(Map.of("commandName","speak","text","移项之后"));
        run.record(Map.of("commandName","write_latex","latex","x=3"));
        run.record(Map.of("commandName","speak","text","未播放"));
        run.record(Map.of("commandName","draw","elementId","pending"));
        var before = new State(List.of(Map.of("role","user","text","原问题"),
                Map.of("role","assistant","text","第一句"),
                Map.of("role","user","turnId",ID,"text","追问"),
                Map.of("role","assistant","turnId",ID,"text","整段生成内容")),run.snapshot());
        var cut = ClonePlayback.cut(before,new ClonePlayback.Checkpoint(ID,Set.of(1,3),Map.of(0,2)));
        assertThat(cut.events()).hasSize(2);
        assertThat(cut.events().get(0)).containsEntry("text","移项");
        String context = ClonePlayback.context(cut,"选中公式");
        assertThat(context).containsSubsequence("原问题","第一句","追问","x=3","移项","选中公式")
                .doesNotContain("整段生成内容","未播放","之后");
        assertThat(ClonePlayback.cut(cut,new ClonePlayback.Checkpoint("old-turn",Set.of(),Map.of()))).isSameAs(cut);
    }

    @Test void oldCleanupCannotUnlockOrPublishIntoReplacement() {
        var old = runs.begin(1L, ID);
        assertThat(runs.begin(1L,"duplicate")).isNull();
        old.stop();
        runs.end(1L,old);
        var next = runs.begin(1L,"replacement");
        runs.end(1L,old);
        assertThat(runs.get(1L)).isSameAs(next);
        assertThatThrownBy(() -> old.record(Map.of("commandName","draw"))).isInstanceOf(CancellationException.class);
        assertThatThrownBy(old::start).isInstanceOf(CancellationException.class);
    }

    @Test void checkpointRequiresBoundedValidInput() {
        assertThat(new ClonePlayback.Checkpoint(null,Set.of(),Map.of()).valid()).isFalse();
        assertThat(new ClonePlayback.Checkpoint(ID,null,Map.of()).valid()).isFalse();
        assertThat(new ClonePlayback.Checkpoint(ID,Set.of(),Map.of()).valid()).isTrue();
    }
}
