ALTER TABLE approval_request DROP CONSTRAINT approval_target;
ALTER TABLE approval_request ADD CONSTRAINT approval_target CHECK (
    (request_type = 'ADJUSTMENT' AND member_id IS NOT NULL AND target_id IS NULL)
    OR (request_type IN ('RULE_ACTIVATION', 'REWARD_CHANGE', 'FACT_UPGRADE') AND member_id IS NULL AND target_id IS NOT NULL)
);
