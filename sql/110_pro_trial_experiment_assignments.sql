CREATE TABLE IF NOT EXISTS pro_trial_experiment_assignments (
    experiment_key VARCHAR(100) NOT NULL,
    clerk_user_id VARCHAR(64) NOT NULL,
    variant VARCHAR(16) NOT NULL,
    rollout_phase VARCHAR(16) NOT NULL,
    assigned_at DATETIME(6) NOT NULL COMMENT 'UTC',
    PRIMARY KEY (experiment_key, clerk_user_id),
    KEY idx_pro_trial_assignment_time (experiment_key, assigned_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
