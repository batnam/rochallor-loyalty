-- An explicit negative membership resolution, separate from the immutable member ledger.
CREATE TABLE payment_without_target (
    event_id TEXT PRIMARY KEY,
    customer_id BIGINT NOT NULL,
    currency VARCHAR(8),
    amount_minor BIGINT,
    refunded_minor BIGINT NOT NULL DEFAULT 0,
    fully_reversed BOOLEAN NOT NULL DEFAULT false,
    request JSONB NOT NULL
);

-- An account close can reach us after its business timestamp. Exclude that interval
-- even if a tier observation was written before the Kafka close reached Core.
CREATE TABLE late_member_closure (
    member_id BIGINT NOT NULL REFERENCES member(member_id),
    closed_from TIMESTAMPTZ NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (member_id, closed_from)
);
