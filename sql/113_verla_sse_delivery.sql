-- MySQL 8. Stop all Inbox writers and drain old transactions first. Run once.
-- Java queue signals have no Python event_seq. NULL preserves the unique
-- (session_id,event_seq) constraint for every Python event, including READY.
ALTER TABLE verla_event_inbox
    MODIFY COLUMN event_seq BIGINT NULL COMMENT 'Positive Python sequence; NULL for Java queue signals',
    ADD COLUMN delivery_seq BIGINT NULL COMMENT 'Visible SSE cursor within a conversation',
    ADD COLUMN delivery_progress JSON NULL COMMENT 'Computed assignment progress at processing time',
    ADD UNIQUE KEY uk_conv_delivery (conversation_id, delivery_seq);

CREATE TABLE verla_sse_cursor (
    conversation_id BIGINT NOT NULL PRIMARY KEY,
    last_seq BIGINT NOT NULL
) ENGINE=InnoDB;

-- Seed above all old IDs, including outstanding READY rows. Old reconnect IDs remain valid.
START TRANSACTION;
INSERT INTO verla_sse_cursor (conversation_id, last_seq)
SELECT conversation_id, MAX(id) FROM verla_event_inbox GROUP BY conversation_id;

UPDATE verla_event_inbox SET delivery_seq = id
WHERE status = 'PROCESSED' AND delivery_seq IS NULL
  AND NOT (RIGHT(event_type, 16) = 'ARTIFACT_UPDATED'
           AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(payload_json, '$.payload.kind')),
                        JSON_UNQUOTE(JSON_EXTRACT(payload_json, '$.kind')), '') = 'assignment_code_file');
COMMIT;
