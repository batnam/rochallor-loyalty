CREATE TABLE fact_upgrade (
    upgrade_id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    program_id BIGINT NOT NULL,
    maker TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    proposal JSONB NOT NULL,
    activation_request_id BIGINT UNIQUE,
    applied_at TIMESTAMPTZ
);
