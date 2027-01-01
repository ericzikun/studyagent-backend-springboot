-- Apply before enabling phase 3. Independent of the locked membership and order rows.
-- Never release an unresolved attempt solely by age.
CREATE TABLE IF NOT EXISTS billing_checkout_attempts (
    clerk_user_id VARCHAR(128) NOT NULL,
    purchase_scope VARCHAR(128) NOT NULL,
    customer_id VARCHAR(255) NOT NULL,
    attempt_id VARCHAR(64) NOT NULL UNIQUE,
    request_key VARCHAR(255) NOT NULL,
    session_id VARCHAR(255) NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (clerk_user_id, purchase_scope)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
