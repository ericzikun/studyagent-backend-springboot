package com.studyagent.service.application.demo.note;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.nio.file.Path;
import java.util.List;
import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.service.application.verla.tts.VideoTutorTtsService;
import org.junit.jupiter.api.io.TempDir;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NoteBlogTtsServiceTest {

    @Test
    void emitsOneStartForActualSynthesisAndNoneForCachedAudio(@TempDir Path folder) throws Exception {
        var tts = mock(VideoTutorTtsService.class);
        var analytics = mock(AnalyticsService.class);
        when(tts.isReady()).thenReturn(true);
        when(tts.sampleRate()).thenReturn(16000);
        when(tts.openWithVoice(anyString(), eq(1.0), anyString()))
                .thenThrow(new VideoTutorTtsService.TtsUnavailableException("synthetic test failure"));

        var properties = new NoteBlogAudioProperties();
        properties.setDir(folder.toString());
        properties.setSecret("test");
        var service = new NoteBlogTtsService(tts, properties);
        service.setAnalytics(analytics);
        try {
            assertThatThrownBy(() -> service.cache(3L, "Test paragraph.", "user_test"))
                    .isInstanceOf(NoteBlogTtsService.TtsUnavailable.class);
            var cacheDir = folder.resolve("3");
            String input = "Test paragraph.|" + properties.getHostVoice() + "|16000";
            String name = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8))) + ".wav";
            var wav = ByteBuffer.allocate(1644).order(ByteOrder.LITTLE_ENDIAN);
            wav.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(1636)
                    .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                    .putShort((short) 1).putShort((short) 1).putInt(16000).putInt(32000)
                    .putShort((short) 2).putShort((short) 16)
                    .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(1600);
            Files.write(cacheDir.resolve(name), wav.array());
            service.synthesize(3L, "Test paragraph.", "user_test");
            verify(analytics).capture(eq("user_test"), eq("note:podcast:synthesis_started"),
                    argThat(props -> "podcast".equals(props.get("subfeature")) &&
                            Long.valueOf(3L).equals(props.get("note_conversation_id"))));
            verify(tts).openWithVoice(anyString(), eq(1.0), anyString());
            verifyNoMoreInteractions(analytics);
        } finally {
            service.shutdown();
        }
    }

    @Test
    void splitTurnsParsesTwoSpeakersAndAlignsParagraphIndexes() {
        String markdown = """
                # 注意力机制

                **主持人**：今天我们聊注意力。

                **讲解人**: 它让模型自己选择重点。

                **主持人**：最后总结一下。
                """;

        List<NoteBlogTtsService.Turn> turns = NoteBlogTtsService.splitTurns(markdown);

        assertThat(turns).hasSize(4);
        assertThat(turns.get(0).paragraphIndex()).isZero();
        assertThat(turns.get(0).speaker()).isNull();
        assertThat(turns.get(1).paragraphIndex()).isEqualTo(1);
        assertThat(turns.get(1).speaker()).isEqualTo("主持人");
        assertThat(turns.get(1).text()).isEqualTo("今天我们聊注意力。");
        assertThat(turns.get(2).speaker()).isEqualTo("讲解人");
        assertThat(turns.get(3).paragraphIndex()).isEqualTo(3);
    }

    @Test
    void speakerRoleMapsHostAndGuestLabelsInChineseAndEnglish() {
        assertThat(NoteBlogTtsService.speakerRole("主持人")).isEqualTo("host");
        assertThat(NoteBlogTtsService.speakerRole("Host")).isEqualTo("host");
        assertThat(NoteBlogTtsService.speakerRole("讲解人")).isEqualTo("guest");
        assertThat(NoteBlogTtsService.speakerRole("Explainer")).isEqualTo("guest");
        assertThat(NoteBlogTtsService.speakerRole("小智")).isNull();
    }

    @Test
    void splitTurnsKeepsLegacyArticleAsUnlabeledParagraphs() {
        String markdown = """
                # 标题

                第一段正文。

                第二段正文。
                """;

        List<NoteBlogTtsService.Turn> turns = NoteBlogTtsService.splitTurns(markdown);

        assertThat(turns).hasSize(3);
        assertThat(turns).allSatisfy(turn -> assertThat(turn.speaker()).isNull());
    }
}
