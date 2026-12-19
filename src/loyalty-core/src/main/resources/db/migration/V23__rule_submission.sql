ALTER TABLE approval_request
    ADD COLUMN submission_bank TEXT,
    ADD COLUMN submission_key TEXT,
    ADD COLUMN expected_version INTEGER,
    ADD CONSTRAINT one_rule_submission UNIQUE (submission_bank, submission_key);
