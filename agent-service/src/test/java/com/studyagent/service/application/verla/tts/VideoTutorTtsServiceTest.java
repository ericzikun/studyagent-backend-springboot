package com.studyagent.service.application.verla.tts;

import org.junit.jupiter.api.Test;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import static org.mockito.Mockito.*;

import static org.assertj.core.api.Assertions.assertThat;

class VideoTutorTtsServiceTest {

    @Test
    void toSpokenStripsMarkupMathAndSlashes() {
        String spoken = VideoTutorTtsService.toSpoken(
                "<h1>顶点式</h1><b>y = a(x-h)²+k</b>$x^2$ **重点**", 280);
        assertThat(spoken).doesNotContain("<h1>", "<b>", "$", "**");
        assertThat(spoken).contains("顶点式");
        assertThat(spoken).contains("公式");
    }

    @Test
    void toSpokenTruncatesLongNarration() {
        String spoken = VideoTutorTtsService.toSpoken("一".repeat(400), 280);
        assertThat(spoken).hasSize(280);
    }

    @Test
    void toSpokenOnBlankTextIsEmpty() {
        assertThat(VideoTutorTtsService.toSpoken("  <br>  ", 280)).isEmpty();
    }

    @Test
    void preconnectIsBoundedAndConsumedOnceWithoutSharingAudio() {
        var props = new VideoTutorTtsProperties();
        props.setApiKey("offline-test");
        props.setMaxConcurrency(1);
        var connections = new AtomicInteger();
        var service = new VideoTutorTtsService(props) {
            @Override
            CompletableFuture<WebSocket> connectSocket(WebSocket.Listener listener) {
                int n = connections.incrementAndGet();
                var ws = mock(WebSocket.class);
                listener.onOpen(ws);
                when(ws.sendText(anyString(), eq(true))).thenAnswer(invocation -> {
                    String frame = invocation.getArgument(0);
                    if (frame.contains("run-task")) {
                        listener.onText(ws, "{\"header\":{\"event\":\"task-started\"}}", true);
                    } else if (frame.contains("continue-task")) {
                        listener.onBinary(ws, ByteBuffer.wrap(new byte[]{(byte) n, 0}), true);
                    } else {
                        listener.onText(ws, "{\"header\":{\"event\":\"task-finished\"}}", true);
                    }
                    return CompletableFuture.completedFuture(ws);
                });
                return CompletableFuture.completedFuture(ws);
            }
        };
        service.warmUp();
        service.warmUp();
        assertThat(connections.get()).isEqualTo(1);
        for (int i = 1; i <= 2; i++) {
            try (var stream = service.open("hello", 1.0)) {
                assertThat(service.availableSlots()).isZero();
                assertThat(stream.serverTiming()).contains("queue;dur=", "synth;dur=");
                var out = new java.io.ByteArrayOutputStream();
                stream.writeTo(out);
                assertThat(out.toByteArray()).containsExactly((byte) i, (byte) 0);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
            assertThat(service.availableSlots()).isEqualTo(1);
            assertThat(connections.get()).isEqualTo(i + 1);
        }
    }
}
