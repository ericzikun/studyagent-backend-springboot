package com.studyagent.service.application.demo.note;

import com.studyagent.service.application.demo.DemoNoteService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NoteStaleGeneratingReaperTest {

    @Test
    void reap_delegates_to_the_service_with_the_configured_threshold() {
        DemoNoteService service = mock(DemoNoteService.class);
        when(service.failStaleGenerating(30)).thenReturn(3);

        new NoteStaleGeneratingReaper(service, 30).reap();

        verify(service).failStaleGenerating(30);
    }

    @Test
    void reap_swallows_repository_failures() {
        DemoNoteService service = mock(DemoNoteService.class);
        when(service.failStaleGenerating(30)).thenThrow(new RuntimeException("db down"));

        assertDoesNotThrow(() -> new NoteStaleGeneratingReaper(service, 30).reap());
    }

    @Test
    void reap_stays_quiet_when_nothing_is_stale() {
        DemoNoteService service = mock(DemoNoteService.class);
        when(service.failStaleGenerating(30)).thenReturn(0);

        new NoteStaleGeneratingReaper(service, 30).reap();

        verify(service).failStaleGenerating(30);
    }
}
