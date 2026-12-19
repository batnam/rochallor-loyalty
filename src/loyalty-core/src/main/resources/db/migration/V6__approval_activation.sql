ALTER TABLE approval_request
    ALTER COLUMN member_id DROP NOT NULL,
    ADD COLUMN target_id BIGINT,
    ADD CONSTRAINT approval_target CHECK (
        (request_type = 'ADJUSTMENT' AND member_id IS NOT NULL AND target_id IS NULL)
        OR (request_type IN ('RULE_ACTIVATION', 'REWARD_CHANGE') AND member_id IS NULL AND target_id IS NOT NULL)
    );
