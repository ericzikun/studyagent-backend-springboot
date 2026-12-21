-- Apply before rolling out the shared upload ticket service.
ALTER TABLE verla_attachments
    ADD COLUMN upload_parse_skipped TINYINT(1) NULL
    COMMENT 'NULL: pending or legacy; 0: confirmed with parse; 1: confirmed without parse';
