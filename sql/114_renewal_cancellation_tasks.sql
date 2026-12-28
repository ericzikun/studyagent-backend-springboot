-- Apply before deploying the B28 cancellation handler and its reconciliation job.
-- Independent of user_subscriptions so an intent can commit while that row is locked.
CREATE TABLE IF NOT EXISTS renewal_cancellation_tasks (
    invoice_id VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    subscription_id VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    clerk_user_id VARCHAR(255) NOT NULL,
    next_run_at DATETIME NULL,
    attempts INT NOT NULL DEFAULT 0,
    last_error VARCHAR(160) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_cancel_due (next_run_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='Pending B28 cancellations. NULL next_run_at requires manual review';
