-- A timed-out reserve can arrive after pre-dispatch recovery found no hold.
-- Retain the exclusion for the same lifetime as the order's idempotency key.
CREATE TABLE cashback_reservation_fence (
    idempotency_key VARCHAR(128) PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
