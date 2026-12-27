-- Install after 114. Notification retries never update the original cancellation task.
-- next_check/opened_at are epoch seconds. A NULL next_check means the case has closed.
CREATE TABLE IF NOT EXISTS renewal_cancellation_alerts (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    invoice_id VARCHAR(255) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    task_created_at DATETIME NOT NULL,
    opened_at BIGINT NOT NULL,
    stage TINYINT NOT NULL DEFAULT 0 COMMENT '0 unsent, 1 initial, 2 reminder, 3 overdue, 4 closed',
    urgent_sent BOOLEAN NOT NULL DEFAULT FALSE,
    failures INT NOT NULL DEFAULT 0,
    last_error VARCHAR(80) NULL,
    next_check BIGINT NULL,
    lease_token VARCHAR(36) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_cancel_alert_task (invoice_id, task_created_at),
    INDEX idx_cancel_alert_due (next_check, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
  COMMENT='Delivery state for manual review alerts only';
