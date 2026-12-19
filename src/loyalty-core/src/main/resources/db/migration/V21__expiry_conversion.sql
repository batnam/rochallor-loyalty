ALTER TABLE approval_request DROP CONSTRAINT approval_target;
ALTER TABLE approval_request ADD CONSTRAINT approval_target CHECK (
    (request_type = 'ADJUSTMENT' AND member_id IS NOT NULL AND target_id IS NULL)
    OR (request_type IN ('RULE_ACTIVATION', 'REWARD_CHANGE', 'FACT_UPGRADE', 'EXPIRY_CHANGE')
        AND member_id IS NULL AND target_id IS NOT NULL)
);

CREATE TABLE expiry_conversion (
    request_id BIGINT PRIMARY KEY REFERENCES approval_request(approval_request_id),
    program_id BIGINT NOT NULL,
    cohort_id BIGINT NOT NULL REFERENCES point_cohort(cohort_id),
    remaining BIGINT NOT NULL CHECK (remaining > 0),
    original TIMESTAMPTZ NOT NULL,
    proposed TIMESTAMPTZ NOT NULL CHECK (proposed < original),
    grace_days INTEGER NOT NULL CHECK (grace_days > 0),
    approved_at TIMESTAMPTZ,
    notice_ref TEXT UNIQUE,
    notified_at TIMESTAMPTZ,
    effective_at TIMESTAMPTZ,
    applied_at TIMESTAMPTZ
);
CREATE UNIQUE INDEX single_approved_conversion ON expiry_conversion(cohort_id)
    WHERE approved_at IS NOT NULL AND applied_at IS NULL;
