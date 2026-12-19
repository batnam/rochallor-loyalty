-- A null request on an old key means the old delivery completed.
ALTER TABLE idempotency_key
    ADD COLUMN pending_request TEXT,
    ADD COLUMN next_attempt TIMESTAMPTZ;
CREATE INDEX idx_delivery_due ON idempotency_key(next_attempt) WHERE pending_request IS NOT NULL;
