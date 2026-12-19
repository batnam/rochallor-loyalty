CREATE TABLE returnable_grant (
    source_ref TEXT PRIMARY KEY,
    event_id TEXT NOT NULL,
    program_id BIGINT NOT NULL,
    benefit TEXT NOT NULL,
    points BIGINT NOT NULL CHECK (points > 0),
    returned BIGINT NOT NULL DEFAULT 0 CHECK (returned BETWEEN 0 AND points),
    occurred_at TIMESTAMPTZ NOT NULL,
    source_cap JSONB,
    UNIQUE(event_id,program_id,benefit),
    FOREIGN KEY(event_id,program_id) REFERENCES policy_decision ON DELETE CASCADE
);
CREATE TABLE cap_release (
    release_id TEXT PRIMARY KEY,
    source_ref TEXT NOT NULL REFERENCES returnable_grant ON DELETE CASCADE,
    points BIGINT NOT NULL CHECK (points > 0)
);
