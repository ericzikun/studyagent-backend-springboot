package com.studyagent.service.application.demo.note;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.api.ApiCode;
import com.studyagent.common.exception.BusinessException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 模拟试卷确定性批改工具：
 * <ul>
 *   <li>客观题（单选 / 判断 / 多选）在 Java 侧即时判分；</li>
 *   <li>若试卷包含非空简答题回答，则标记 {@code status=GRADING} 交由 Python 批量 AI 批改；</li>
 *   <li>否则直接落盘 {@code status=GRADED}，零额外延迟返回完整成绩单。</li>
 * </ul>
 */
public final class NoteQuizScoringSupport {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private NoteQuizScoringSupport() {
    }

    public record GradedAttemptDraft(String attemptJson, boolean needsAiGrading) {
    }

    @SuppressWarnings("unchecked")
    public static GradedAttemptDraft buildSubmittedAttempt(
            String quizJson,
            Map<String, Object> rawAnswers,
            Integer durationSec,
            String outputLanguage) {
        if (quizJson == null || quizJson.isBlank()) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "当前会话尚未生成模拟试卷");
        }
        Map<String, Object> quizObj;
        try {
            Object parsed = MAPPER.readValue(quizJson, Object.class);
            if (parsed instanceof List<?> list) {
                quizObj = Map.of("questions", list);
            } else if (parsed instanceof Map<?, ?> map) {
                quizObj = (Map<String, Object>) map;
            } else {
                throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "模拟试卷数据格式异常");
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "无法解析模拟试卷数据");
        }

        Object rawQuestions = quizObj.get("questions");
        if (!(rawQuestions instanceof List<?> questionList) || questionList.isEmpty()) {
            throw new BusinessException(ApiCode.ILLEGAL_STATE.getCode(), "模拟试卷题目为空");
        }

        Map<String, Object> answers = rawAnswers == null ? Map.of() : rawAnswers;
        Map<String, Object> normalizedAnswers = new LinkedHashMap<>();
        Map<String, Object> results = new LinkedHashMap<>();

        boolean needsAiGrading = false;
        int totalScore = 0;
        int earnedScore = 0;
        int correctCount = 0;
        int totalQuestions = 0;
        boolean zh = isChineseLanguage(outputLanguage);

        for (int i = 0; i < questionList.size(); i++) {
            Object item = questionList.get(i);
            if (!(item instanceof Map<?, ?> qRaw)) {
                continue;
            }
            totalQuestions++;
            String qId = nonBlank(qRaw.get("id"), "q" + (i + 1));
            String type = resolveType(qRaw);
            int maxScore = resolveScore(qRaw.get("score"), type);
            totalScore += maxScore;

            Object submitted = lookupAnswer(answers, qId, i);
            if ("short_answer".equals(type)) {
                String text = submitted == null ? "" : String.valueOf(submitted).trim();
                if (text.length() > 2000) {
                    text = text.substring(0, 2000);
                }
                normalizedAnswers.put(qId, text);
                if (text.isEmpty()) {
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("correct", false);
                    res.put("earnedScore", 0);
                    res.put("maxScore", maxScore);
                    res.put("feedback", zh ? "未作答" : "Unanswered.");
                    results.put(qId, res);
                } else {
                    needsAiGrading = true;
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("pending", true);
                    res.put("earnedScore", 0);
                    res.put("maxScore", maxScore);
                    results.put(qId, res);
                }
                continue;
            }

            if ("multiple_choice".equals(type)) {
                List<Integer> expected = toSortedIntList(qRaw.get("answerIndices"));
                List<Integer> chosen = toSortedIntList(submitted);
                if (!chosen.isEmpty()) {
                    normalizedAnswers.put(qId, chosen);
                }
                boolean correct = !expected.isEmpty() && expected.equals(chosen);
                int earned = correct ? maxScore : 0;
                earnedScore += earned;
                if (correct) {
                    correctCount++;
                }
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("correct", correct);
                res.put("earnedScore", earned);
                res.put("maxScore", maxScore);
                results.put(qId, res);
                continue;
            }

            // single_choice / true_false
            Integer expected = toInt(qRaw.get("answerIndex"));
            Integer chosen = toInt(submitted);
            if (chosen != null) {
                normalizedAnswers.put(qId, chosen);
            }
            boolean correct = expected != null && expected.equals(chosen);
            int earned = correct ? maxScore : 0;
            earnedScore += earned;
            if (correct) {
                correctCount++;
            }
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("correct", correct);
            res.put("earnedScore", earned);
            res.put("maxScore", maxScore);
            results.put(qId, res);
        }

        String nowIso = Instant.now().toString();
        Map<String, Object> attempt = new LinkedHashMap<>();
        attempt.put("attemptId", UUID.randomUUID().toString());
        attempt.put("status", needsAiGrading ? "GRADING" : "GRADED");
        attempt.put("submittedAt", nowIso);
        if (!needsAiGrading) {
            attempt.put("gradedAt", nowIso);
        }
        attempt.put("durationSec", durationSec == null || durationSec < 0 ? 0 : durationSec);
        attempt.put("totalScore", totalScore);
        attempt.put("earnedScore", earnedScore);
        attempt.put("correctCount", correctCount);
        attempt.put("totalQuestions", totalQuestions);
        attempt.put("answers", normalizedAnswers);
        attempt.put("results", results);

        try {
            return new GradedAttemptDraft(MAPPER.writeValueAsString(attempt), needsAiGrading);
        } catch (Exception ex) {
            throw new BusinessException(ApiCode.INTERNAL_ERROR.getCode(), "序列化试卷作答失败");
        }
    }

    private static Object lookupAnswer(Map<String, Object> answers, String qId, int index) {
        if (answers.containsKey(qId)) {
            return answers.get(qId);
        }
        String idxKey = String.valueOf(index);
        if (answers.containsKey(idxKey)) {
            return answers.get(idxKey);
        }
        return null;
    }

    private static String resolveType(Map<?, ?> qRaw) {
        Object t = qRaw.get("type");
        if (t != null) {
            String normalized = String.valueOf(t).trim().toLowerCase(Locale.ROOT);
            if (Set.of("single_choice", "true_false", "multiple_choice", "short_answer").contains(normalized)) {
                return normalized;
            }
        }
        if (qRaw.get("answerIndices") instanceof List<?>) {
            return "multiple_choice";
        }
        if (qRaw.get("referenceAnswer") != null && qRaw.get("options") == null) {
            return "short_answer";
        }
        return "single_choice";
    }

    private static int resolveScore(Object raw, String type) {
        Integer parsed = toInt(raw);
        if (parsed != null && parsed > 0 && parsed <= 100) {
            return parsed;
        }
        return switch (type) {
            case "true_false" -> 6;
            case "multiple_choice" -> 9;
            case "short_answer" -> 15;
            default -> 8;
        };
    }

    private static Integer toInt(Object val) {
        if (val == null || val instanceof Boolean) {
            return null;
        }
        if (val instanceof Number n) {
            return n.intValue();
        }
        String s = String.valueOf(val).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static List<Integer> toSortedIntList(Object val) {
        if (!(val instanceof List<?> rawList)) {
            return List.of();
        }
        Set<Integer> set = new LinkedHashSet<>();
        for (Object item : rawList) {
            Integer parsed = toInt(item);
            if (parsed != null && parsed >= 0) {
                set.add(parsed);
            }
        }
        List<Integer> list = new ArrayList<>(set);
        Collections.sort(list);
        return list;
    }

    private static String nonBlank(Object val, String fallback) {
        if (val == null) {
            return fallback;
        }
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? fallback : s;
    }

    private static boolean isChineseLanguage(String outputLanguage) {
        if (outputLanguage == null) {
            return false;
        }
        String code = outputLanguage.trim().toLowerCase(Locale.ROOT);
        return code.startsWith("zh") || code.contains("chinese");
    }
}
