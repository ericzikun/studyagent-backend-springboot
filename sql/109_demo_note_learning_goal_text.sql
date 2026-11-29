-- 学习目标从枚举码改为用户自由文本（最长 120 字）。
-- 旧枚举码仍兼容；仅放宽列宽。可重复执行。
USE studyagent;

ALTER TABLE demo_note_conversation
    MODIFY COLUMN learning_goal VARCHAR(255) NULL
    COMMENT '表单：学习目标（用户自由文本）';
