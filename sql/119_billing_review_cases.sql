-- Manual migration after 118. No operator, scope or business data is seeded.
-- Operator codes are stable pseudonyms. Never recycle a code or change its binding.
CREATE TABLE IF NOT EXISTS billing_review_operators (
    environment VARCHAR(8) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    operator_code VARCHAR(40) NOT NULL,
    clerk_user_id VARCHAR(128) NOT NULL,
    PRIMARY KEY (environment, merchant, operator_code),
    UNIQUE KEY uq_operator_user (environment, merchant, clerk_user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS billing_review_case_scopes (
    grant_id BIGINT NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    queue_code VARCHAR(16) NOT NULL,
    PRIMARY KEY (grant_id,merchant,queue_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS billing_review_cases (
    case_ref CHAR(36) PRIMARY KEY,
    environment VARCHAR(8) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    queue_code VARCHAR(16) NOT NULL,
    category VARCHAR(32) NOT NULL,
    risk_level VARCHAR(2) NOT NULL,
    impact VARCHAR(24) NOT NULL,
    subject_kind VARCHAR(24) NOT NULL,
    subject_ref VARCHAR(128) NOT NULL,
    stage VARCHAR(16) NOT NULL,
    owner_code VARCHAR(40),
    helper_code VARCHAR(40),
    reviewer_code VARCHAR(40),
    waiting_for VARCHAR(24),
    due_at BIGINT NOT NULL,
    external_at BIGINT,
    follow_at BIGINT,
    case_version BIGINT NOT NULL,
    evidence_version BIGINT NOT NULL,
    submitted_snapshot CHAR(64),
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    UNIQUE KEY uq_manual_problem (environment,merchant,queue_code,category,subject_kind,subject_ref),
    INDEX idx_review_queue (environment,merchant,queue_code,stage,risk_level,due_at),
    INDEX idx_review_owner (environment,merchant,owner_code,stage)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS billing_review_evidence (
    case_ref CHAR(36) NOT NULL,
    evidence_version BIGINT NOT NULL,
    subject_kind VARCHAR(24) NOT NULL,
    subject_ref VARCHAR(128) NOT NULL,
    evidence_source VARCHAR(24) NOT NULL,
    statement_text VARCHAR(600) NOT NULL,
    recorded_by VARCHAR(40) NOT NULL,
    recorded_at BIGINT NOT NULL,
    PRIMARY KEY(case_ref,evidence_version),
    INDEX idx_review_lookup (subject_ref,case_ref)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS billing_review_activities (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    environment VARCHAR(8) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    case_ref CHAR(36) NOT NULL,
    actor VARCHAR(40) NOT NULL,
    request_id CHAR(36) NOT NULL,
    request_digest CHAR(64) NOT NULL,
    action_code VARCHAR(24) NOT NULL,
    from_stage VARCHAR(16),
    to_stage VARCHAR(16) NOT NULL,
    target_code VARCHAR(40),
    note_text VARCHAR(600),
    waiting_for VARCHAR(24),
    follow_at BIGINT,
    case_version BIGINT NOT NULL,
    evidence_version BIGINT NOT NULL,
    created_at BIGINT NOT NULL,
    UNIQUE KEY uq_review_request (environment, merchant, actor, request_id),
    INDEX idx_review_history (case_ref,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
