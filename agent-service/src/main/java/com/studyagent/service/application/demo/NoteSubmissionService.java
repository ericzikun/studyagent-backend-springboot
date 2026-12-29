package com.studyagent.service.application.demo;

import com.studyagent.service.application.demo.dto.NoteGenerateDispatchResult;
import com.studyagent.service.application.demo.dto.NoteTurnContext;
import com.studyagent.service.application.demo.dto.NoteTurnPreparation;
import com.studyagent.service.domain.demo.note.NoteConversation;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/** 业务状态和待派发命令共用一个写事务。 */
@Service
@RequiredArgsConstructor
public class NoteSubmissionService {
    private final DemoNoteService notes;
    private final NoteVerlaCommandDispatcher dispatcher;

    @Transactional
    public NoteConversation submitQuiz(String userId, Long id, Map<String, Object> answers, Integer durationSec) {
        var submitted = notes.submitQuizAttempt(userId, id, answers, durationSec);
        if (submitted.needsAiGrading()) {
            dispatcher.dispatchQuizGrading(submitted.conversation(), submitted.attemptId());
        }
        return submitted.conversation();
    }

    @Transactional
    public NoteGenerateDispatchResult generate(String userId, Long id, NoteConversation source, NoteTurnContext turn) {
        NoteTurnPreparation prepared = turn.isFirstTurn()
                ? notes.saveFirstTurn(userId, id, source, turn.getMessage())
                : notes.prepareFollowUpTurn(userId, id, turn.getMessage());
        turn.setHistory(prepared.getHistory());
        return dispatcher.dispatch(prepared.getConversation(), turn);
    }
}
