-- AI Note 模拟试卷作答与 AI 批改结果持久化
ALTER TABLE demo_note_conversation
    ADD COLUMN quiz_attempt_json LONGTEXT NULL AFTER quiz_json;
