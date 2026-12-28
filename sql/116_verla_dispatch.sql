-- Phase 2B. Drain old publishers and in-flight work before enabling admission.
-- First startup inserts missing pool limits from the existing environment.
-- To change limits, align DB and environment during maintenance. Never truncate occupancy.
CREATE TABLE verla_dispatch_pool (
    pool_code VARCHAR(24) NOT NULL PRIMARY KEY,
    max_concurrency INT UNSIGNED NOT NULL COMMENT '0 disables the limit'
) ENGINE=InnoDB;

CREATE TABLE verla_dispatch_occupancy (
    session_id BIGINT NOT NULL PRIMARY KEY,
    pool_code VARCHAR(24) NOT NULL,
    acquired_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_dispatch_pool_age (pool_code, acquired_at)
) ENGINE=InnoDB;

-- Set before crossing the broker boundary. A lost confirm survives reclaim/restart.
ALTER TABLE mq_outbox
    ADD COLUMN delivery_uncertain TINYINT NOT NULL DEFAULT 0;
-- Older attempts lack proof of non-delivery. Run after stopping old publishers.
UPDATE mq_outbox SET delivery_uncertain=1
WHERE status=3 OR (status=0 AND (retry_count>0 OR last_claimed_at IS NOT NULL));
