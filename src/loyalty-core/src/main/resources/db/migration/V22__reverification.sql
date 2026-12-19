CREATE TABLE identity_reverification (
    receipt VARCHAR(128) PRIMARY KEY,
    customer_id BIGINT NOT NULL REFERENCES customer_identity(customer_id),
    verified_at TIMESTAMPTZ NOT NULL,
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX verification_by_customer ON identity_reverification(customer_id,verified_at);
