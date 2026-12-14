package com.studyagent.api.dto.demo.note;

import lombok.Data;

import java.util.Map;

/**
 * 模拟试卷作答提交请求体。
 */
@Data
public class NoteQuizSubmitRequest {

    /** 按题目 id 索引的答案：单选/判断为整型序号，多选为序号列表，填空/简答为文本。 */
    private Map<String, Object> answers;

    /** 本次作答用时（秒）。 */
    private Integer durationSec;
}
