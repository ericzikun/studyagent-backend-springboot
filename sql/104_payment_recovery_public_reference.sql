-- Apply before deploying the public recovery-link code. Accounting and existing mail bodies are unchanged.
-- Re-runnable, including after a partially completed migration. MySQL 8.0+.
SET @has_public_reference = (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='subscription_payment_recoveries' AND column_name='public_reference'
);
SET @ddl = IF(@has_public_reference=0,
    'ALTER TABLE subscription_payment_recoveries ADD COLUMN public_reference VARCHAR(35) CHARACTER SET ascii COLLATE ascii_bin NULL',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- Random bytes, not UUID() (which is time-based in MySQL), protect the external reference from enumeration.
UPDATE subscription_payment_recoveries
SET public_reference=CONCAT('pr_',LOWER(HEX(RANDOM_BYTES(16))))
WHERE public_reference IS NULL;

SET @has_public_reference_index = (
    SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema=DATABASE() AND table_name='subscription_payment_recoveries' AND index_name='uk_recovery_public_reference'
);
SET @ddl = IF(@has_public_reference_index=0,
    'ALTER TABLE subscription_payment_recoveries ADD UNIQUE INDEX uk_recovery_public_reference (public_reference)',
    'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
