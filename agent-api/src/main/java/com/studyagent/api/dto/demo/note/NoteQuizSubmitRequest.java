package com.studyagent.api.dto.demo.note;

import lombok.Data;

import java.util.Map;

/** 提交模拟试卷作答请求体。 */
@Data
public class NoteQuizSubmitRequest {
    /** 题目 id（如 q1..q11）到用户作答的映射：单选/判断为 int，多选为 int[]，简答为 string。 */
    private Map<String, Object> answers;
    /** 作答耗时（秒）。 */
    private Integer durationSec;
}
