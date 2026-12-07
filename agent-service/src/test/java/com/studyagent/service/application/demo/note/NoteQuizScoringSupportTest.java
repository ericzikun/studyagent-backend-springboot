package com.studyagent.service.application.demo.note;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NoteQuizScoringSupportTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String MIXED_EXAM_JSON = """
            {
              "schemaVersion": 2,
              "totalScore": 38,
              "questions": [
                {
                  "id": "q1",
                  "type": "single_choice",
                  "score": 8,
                  "question": "单选",
                  "options": ["A", "B", "C", "D"],
                  "answerIndex": 1
                },
                {
                  "id": "q2",
                  "type": "true_false",
                  "score": 6,
                  "question": "判断",
                  "options": ["正确", "错误"],
                  "answerIndex": 0
                },
                {
                  "id": "q3",
                  "type": "multiple_choice",
                  "score": 9,
                  "question": "多选",
                  "options": ["A", "B", "C", "D"],
                  "answerIndices": [0, 2]
                },
                {
                  "id": "q4",
                  "type": "short_answer",
                  "score": 15,
                  "question": "简答",
                  "referenceAnswer": "参考答案",
                  "rubric": ["要点1"]
                }
              ]
            }
            """;

    @Test
    void gradesObjectiveImmediatelyAndMarksGradingWhenShortAnswerProvided() throws Exception {
        NoteQuizScoringSupport.GradedAttemptDraft draft = NoteQuizScoringSupport.buildSubmittedAttempt(
                MIXED_EXAM_JSON,
                Map.of(
                        "q1", 1,
                        "q2", 1,
                        "q3", List.of(2, 0),
                        "q4", "我的简答题答案"
                ),
                120,
                "chinese"
        );
        assertTrue(draft.needsAiGrading());
        Map<?, ?> attempt = MAPPER.readValue(draft.attemptJson(), Map.class);
        assertEquals("GRADING", attempt.get("status"));
        assertEquals(38, attempt.get("totalScore"));
        assertEquals(17, attempt.get("earnedScore"));
        assertEquals(2, attempt.get("correctCount"));
        assertEquals(4, attempt.get("totalQuestions"));
    }

    @Test
    void marksGradedImmediatelyWhenShortAnswerLeftBlank() throws Exception {
        NoteQuizScoringSupport.GradedAttemptDraft draft = NoteQuizScoringSupport.buildSubmittedAttempt(
                MIXED_EXAM_JSON,
                Map.of(
                        "q1", 1,
                        "q2", 0,
                        "q3", List.of(0, 2),
                        "q4", "   "
                ),
                95,
                "chinese"
        );
        assertFalse(draft.needsAiGrading());
        Map<?, ?> attempt = MAPPER.readValue(draft.attemptJson(), Map.class);
        assertEquals("GRADED", attempt.get("status"));
        assertEquals(23, attempt.get("earnedScore"));
        assertEquals(3, attempt.get("correctCount"));
    }
}
