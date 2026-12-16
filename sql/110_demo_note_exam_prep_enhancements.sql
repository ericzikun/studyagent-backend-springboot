-- Exam Prep 改造补充列：
-- 1) quiz_attempt_json：持久化模拟试卷最新一次提交作答与批改结果（JSON）；
-- 2) youtube_url：支持课件 + YouTube 双主来源同时使用（及独立保存视频链接）；
-- 3) exam_references_json：持久化四类备考专项参考（sample / syllabus / weakness / rubric）；
-- 4) study_guide_md：持久化备考复习大纲（Markdown）。
-- Apply with --default-character-set=utf8mb4.

USE studyagent;

ALTER TABLE demo_note_conversation
    ADD COLUMN quiz_attempt_json MEDIUMTEXT NULL AFTER quiz_json,
    ADD COLUMN youtube_url VARCHAR(512) NULL AFTER attachment_filename,
    ADD COLUMN exam_references_json MEDIUMTEXT NULL AFTER learning_goal,
    ADD COLUMN study_guide_md MEDIUMTEXT NULL AFTER blog_md;
