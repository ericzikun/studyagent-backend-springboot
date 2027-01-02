-- Manual, offline migration only. No seed accounts. B31 runtime needs SELECT only.
CREATE TABLE IF NOT EXISTS billing_review_role_grants (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    environment VARCHAR(8) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    access_issuer VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    access_subject VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    clerk_user_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    role_code VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    valid_from_epoch BIGINT NOT NULL,
    valid_until_epoch BIGINT NULL,
    revoked_at_epoch BIGINT NULL,
    granted_by VARCHAR(128) NOT NULL,
    revoked_by VARCHAR(128) NULL,
    INDEX idx_review_binding (environment, access_issuer, access_subject, clerk_user_id, revoked_at_epoch),
    CHECK (valid_until_epoch IS NULL OR valid_until_epoch > valid_from_epoch)
) ENGINE=InnoDB;
