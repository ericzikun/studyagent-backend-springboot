-- ============================================================================
-- 110: mq_outbox.payload 由 TEXT 扩为 MEDIUMTEXT
--
-- 现象：长笔记的后续轮 / 补生成派发直接抛
--   MysqlDataTruncation: Data too long for column 'payload' at row 1
-- 用户侧表现为消息发不出去、会话永久停在 generating（prepare 已提交、dispatch 回滚）。
--
-- 根因：NoteVerlaCommandDispatcher.buildPayload 把整篇 note（documentContentMd /
-- noteMd）放进 cmd.note.generate 信封，而 mq_outbox.payload 自 026 起就是 TEXT —
-- 上限 65535 **字节**，utf8mb4 下约 2.1 万中文。实测 74k 字符 / 76,763 字节的笔记
-- 必然失败；近 7 天 payload 最大值已达 61,692 字节，离上限只差 4KB。
--
-- 修法：加宽列而不是拆 payload。「编辑器基线由命令 payload 携带、Python 不回读
-- Java 文档表」是既有约定（与 AiTutor 同款），拆 payload 需要另行设计基线获取通道。
-- MEDIUMTEXT 上限 16MB，远大于任何合理笔记长度。
--
-- 影响面：仅 Java→Python 命令链路。agent_command_inbox.payload_json 与
-- verla_event_inbox.payload_json 都是 JSON 列，只受 max_allowed_packet 约束，
-- 没有这个瓶颈。
--
-- 幂等：MODIFY COLUMN 重复执行无副作用。
-- ============================================================================

USE studyagent;

ALTER TABLE mq_outbox
    MODIFY COLUMN payload MEDIUMTEXT NULL COMMENT 'JSON格式的业务参数';
