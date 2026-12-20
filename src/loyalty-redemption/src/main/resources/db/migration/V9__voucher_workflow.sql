-- Only new Engine-backed voucher orders own a row. Existing holds finish in their original path.
CREATE TABLE voucher_workflow (
    saga_id BIGINT PRIMARY KEY REFERENCES redemption_saga(saga_id),
    reference UUID NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    definition_version INTEGER NOT NULL,
    instance_id TEXT UNIQUE,
    outcome TEXT CHECK (outcome IN ('ISSUED', 'DECLINED', 'EXPIRED')),
    voucher_code VARCHAR(255),
    next_attempt TIMESTAMPTZ DEFAULT now(),
    signalled_at TIMESTAMPTZ
);
CREATE INDEX idx_voucher_workflow_due ON voucher_workflow(next_attempt) WHERE next_attempt IS NOT NULL;
