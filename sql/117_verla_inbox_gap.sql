-- MySQL 8. Keep idx_session_status for per-session reads. Run once before enabling gap scans.
ALTER TABLE verla_event_inbox
    ADD INDEX idx_status_session_seq (status, session_id, event_seq),
    ALGORITHM=INPLACE, LOCK=NONE;
