-- Apply manually after 120. Empty, isolated review state only.
CREATE TABLE IF NOT EXISTS billing_review_run (
    environment VARCHAR(8) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    account_ref VARCHAR(128) NOT NULL,
    start_at BIGINT NOT NULL,
    lease_id CHAR(36),
    lease_end BIGINT NOT NULL DEFAULT 0,
    hourly_cap BIGINT NOT NULL,
    turn_no BIGINT NOT NULL DEFAULT 0,
    hour_slot BIGINT NOT NULL DEFAULT 0,
    requests_used INT NOT NULL DEFAULT 0,
    blocked_until BIGINT NOT NULL DEFAULT 0,
    health VARCHAR(16) NOT NULL,
    PRIMARY KEY(environment,merchant)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS billing_review_reads (
    environment VARCHAR(8) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    kind VARCHAR(24) NOT NULL,
    target_ref VARCHAR(128) NOT NULL,
    next_at BIGINT NOT NULL,
    cursor_value VARCHAR(128) NOT NULL DEFAULT '',
    window_end BIGINT,
    covered_at BIGINT,
    checked_at BIGINT,
    complete_at BIGINT,
    state VARCHAR(16) NOT NULL,
    found_count INT NOT NULL DEFAULT 0,
    PRIMARY KEY(environment,merchant,kind,target_ref),
    INDEX idx_read_due(environment,merchant,next_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS billing_review_cash (
    environment VARCHAR(8) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    object_ref VARCHAR(128) NOT NULL,
    kind VARCHAR(16) NOT NULL,
    charge_ref VARCHAR(128),
    payment_ref VARCHAR(128),
    currency CHAR(3) NOT NULL,
    amount_minor BIGINT NOT NULL,
    reported_refund BIGINT,
    status VARCHAR(48) NOT NULL,
    deadline_at BIGINT,
    created_at BIGINT NOT NULL,
    observed_at BIGINT NOT NULL,
    PRIMARY KEY(environment,merchant,object_ref),
    INDEX idx_cash_charge(environment,merchant,charge_ref),
    INDEX idx_cash_payment(environment,merchant,payment_ref)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;

CREATE TABLE IF NOT EXISTS billing_review_payment_links (
    environment VARCHAR(8) NOT NULL,
    merchant VARCHAR(64) NOT NULL,
    source_ref VARCHAR(128) NOT NULL,
    order_id BIGINT NOT NULL,
    payment_ref VARCHAR(128) NOT NULL,
    invoice_ref VARCHAR(128),
    session_ref VARCHAR(128),
    amount_minor BIGINT,
    currency CHAR(3),
    PRIMARY KEY(environment,merchant,source_ref,order_id),
    INDEX idx_review_payment(environment,merchant,payment_ref),
    INDEX idx_review_order(environment,merchant,order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
