package com.studyagent.service.application.verla.stt;

import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.TextMessage;
import static org.mockito.Mockito.*;

class VideoTutorSttHandlerTest {
    private final WebSocketSession browser = mock(WebSocketSession.class);
    private final WebSocket vendor = mock(WebSocket.class);
    private final VideoTutorSttHandler.AsrSession session = new VideoTutorSttHandler.AsrSession(
            browser, new VideoTutorSttProperties(), "", List.of("zh"));

    @Test void forwardsFragmentedFinalOnceAndResetsBuffer() throws Exception {
        when(browser.isOpen()).thenReturn(true);
        String json = """
                {"header":{"event":"result-generated"},"payload":{"output":{"sentence":{
                "text":"为什么海水蒸发没有盐","sentence_end":true}}}}
                """;
        session.onText(vendor, json.substring(0, 23), false);
        session.onText(vendor, json.substring(23, 55), false);
        verifyNoInteractions(browser);
        session.onText(vendor, json.substring(55), true);
        session.onText(vendor, json.replace("true", "false"), true);
        verify(browser).sendMessage(argThat(m -> m instanceof TextMessage t && t.getPayload().contains("final")));
        verify(browser).sendMessage(argThat(m -> m instanceof TextMessage t && t.getPayload().contains("partial")));
        verify(vendor, times(4)).request(1);
    }

    @Test void pendingFramesPrecedeLiveAudioAndWriteFailureTriggersReconnect() throws Exception {
        when(browser.isOpen()).thenReturn(true);
        session.onOpen(vendor);
        when(vendor.sendBinary(any(), eq(true))).thenAnswer(i -> {
            ByteBuffer data = i.getArgument(0);
            return data.get(0) == 3 ? CompletableFuture.failedFuture(new IllegalStateException())
                    : CompletableFuture.completedFuture(vendor);
        });
        session.feed(new byte[]{1});
        session.feed(new byte[]{2});
        session.activate();
        session.feed(new byte[]{3});
        session.feed(new byte[]{4});
        var order = inOrder(vendor, browser);
        for (byte i = 1; i <= 3; i++) order.verify(vendor).sendBinary(ByteBuffer.wrap(new byte[]{i}), true);
        order.verify(vendor).abort();
        order.verify(browser).sendMessage(argThat(m -> m instanceof TextMessage t && t.getPayload().contains("send-failed")));
        verify(vendor, times(3)).sendBinary(any(), eq(true));
    }
}
