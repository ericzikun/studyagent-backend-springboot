-- After 119. No changes to billing tables, notification jobs or grants.
CREATE TABLE IF NOT EXISTS billing_review_scans (
    environment VARCHAR(8) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    source_code VARCHAR(24) NOT NULL,
    archive_cursor CHAR(36) NOT NULL DEFAULT '',
    cursor_value VARCHAR(255) NOT NULL DEFAULT '',
    started_at BIGINT,
    complete_at BIGINT,
    covered_at BIGINT,
    checked_at BIGINT NOT NULL DEFAULT 0,
    state VARCHAR(16) NOT NULL,
    PRIMARY KEY(environment,merchant,source_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS billing_review_sources (
    environment VARCHAR(8) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    source_code VARCHAR(24) NOT NULL,
    source_key VARCHAR(255) NOT NULL,
    case_ref CHAR(36) NOT NULL,
    fingerprint CHAR(64) NOT NULL,
    PRIMARY KEY(environment,merchant,source_code,source_key,case_ref),
    INDEX idx_source_case(case_ref)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS billing_review_notices (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    case_ref CHAR(36) NOT NULL,
    milestone VARCHAR(24) NOT NULL,
    episode BIGINT NOT NULL,
    deadline_at BIGINT NOT NULL DEFAULT 0,
    state VARCHAR(16) NOT NULL,
    recorded_at BIGINT NOT NULL,
    UNIQUE KEY uq_review_milestone(case_ref,episode,milestone,deadline_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
