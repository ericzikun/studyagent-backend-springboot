-- Exam Prep independent infographic quota:
--   * Same per-plan allowance as AI Notes (Trial 5; Basic 35; Plus 65; Pro 135),
--     metered independently under feature_code = 'exam_prep_infographic'.
-- One-shot migration. Apply with --default-character-set=utf8mb4.

USE studyagent;

ALTER TABLE subscription_plans
    ADD COLUMN exam_prep_infographic_quota BIGINT NOT NULL DEFAULT 0 AFTER note_infographic_quota;

UPDATE subscription_plans
SET exam_prep_infographic_quota = note_infographic_quota,
    updated_at = CURRENT_TIMESTAMP;

INSERT INTO ai_feature_defs (
    feature_code, feature_name, quota_unit, free_quota_period,
    free_quota_amount, is_active, display_order
) VALUES (
    'exam_prep_infographic', 'Exam Prep Infographics', 'count', 'monthly',
    0, 1, 41
)
ON DUPLICATE KEY UPDATE
    feature_name = VALUES(feature_name),
    quota_unit = VALUES(quota_unit),
    free_quota_period = VALUES(free_quota_period),
    free_quota_amount = VALUES(free_quota_amount),
    is_active = VALUES(is_active),
    display_order = VALUES(display_order),
    updated_at = CURRENT_TIMESTAMP;

-- Backfill independent Exam Prep infographic quota for existing active/trialing subscribers
-- without resetting or touching their AI Notes quota.
INSERT INTO user_ai_quotas (
    clerk_user_id, feature_code, free_balance, free_period_start, free_period_end,
    plan_balance, plan_period_start, plan_period_end, paid_balance, version
)
SELECT
    q.clerk_user_id,
    'exam_prep_infographic',
    0,
    q.free_period_start,
    q.free_period_end,
    CASE
        WHEN sp.exam_prep_infographic_quota > 0 THEN sp.exam_prep_infographic_quota
        ELSE q.plan_balance
    END,
    q.plan_period_start,
    q.plan_period_end,
    0,
    0
FROM user_ai_quotas q
LEFT JOIN user_subscriptions us
    ON us.clerk_user_id = q.clerk_user_id
    AND us.status IN ('active', 'trialing')
LEFT JOIN subscription_plans sp
    ON sp.plan_code = us.plan_code
WHERE q.feature_code = 'note_infographic'
  AND (q.plan_balance > 0 OR (q.plan_period_end IS NOT NULL AND q.plan_period_end > NOW()))
ON DUPLICATE KEY UPDATE
    updated_at = CURRENT_TIMESTAMP;
