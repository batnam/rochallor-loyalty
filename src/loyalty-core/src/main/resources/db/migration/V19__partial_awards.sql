CREATE TABLE partial_award_history (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id TEXT NOT NULL,
    program_id BIGINT NOT NULL,
    request JSONB NOT NULL,
    superseded_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY(event_id,program_id) REFERENCES payment_earn(event_id,program_id)
);
