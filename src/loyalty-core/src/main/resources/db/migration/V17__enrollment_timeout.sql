-- A candidate without an account cannot receive a payment or refund ledger entry.
CREATE TABLE payment_excluded_target (
    event_id TEXT NOT NULL,
    program_id BIGINT NOT NULL,
    resolved_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY(event_id, program_id)
);
