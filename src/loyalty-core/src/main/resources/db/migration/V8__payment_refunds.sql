-- The presence of a payment_earn row means the complete rule evaluation committed,
-- even when no points were awarded. The global event ID follows the v1 ingress contract.
CREATE TABLE payment_earn (
    event_id TEXT PRIMARY KEY,
    customer_id BIGINT NOT NULL,
    member_id BIGINT NOT NULL REFERENCES member(member_id),
    program_id BIGINT NOT NULL,
    currency VARCHAR(8),
    amount_minor BIGINT CHECK (amount_minor > 0),
    refunded_minor BIGINT NOT NULL DEFAULT 0 CHECK (refunded_minor BETWEEN 0 AND amount_minor),
    fully_reversed BOOLEAN NOT NULL DEFAULT false,
    request JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE payment_grant (
    event_id TEXT NOT NULL REFERENCES payment_earn(event_id),
    entry_id BIGINT PRIMARY KEY REFERENCES point_ledger(entry_id),
    proportional BOOLEAN NOT NULL
);
CREATE INDEX idx_payment_grant ON payment_grant(event_id, entry_id);

CREATE TABLE payment_refund (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    reversal_id TEXT NOT NULL UNIQUE,
    original_id TEXT NOT NULL,
    customer_id BIGINT NOT NULL,
    amount NUMERIC,
    currency TEXT,
    status VARCHAR(16) NOT NULL DEFAULT 'WAITING',
    reason VARCHAR(48),
    conflicting_replay BOOLEAN NOT NULL DEFAULT false,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    resolved_at TIMESTAMPTZ
);
CREATE INDEX idx_refund_waiting ON payment_refund(original_id, id) WHERE status = 'WAITING';
CREATE TABLE payment_clawback (
    refund_id BIGINT NOT NULL REFERENCES payment_refund(id),
    original_entry_id BIGINT NOT NULL REFERENCES point_ledger(entry_id),
    reversed_entry_id BIGINT NOT NULL UNIQUE REFERENCES point_ledger(entry_id),
    PRIMARY KEY (refund_id, original_entry_id)
);
