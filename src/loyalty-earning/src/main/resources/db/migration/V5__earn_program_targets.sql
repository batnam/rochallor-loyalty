ALTER TABLE earn_event_log ALTER COLUMN event_id TYPE TEXT;
ALTER TABLE earn_event_log ADD COLUMN resolution VARCHAR(32);
ALTER TABLE idempotency_key ALTER COLUMN event_id TYPE TEXT;
ALTER TABLE idempotency_key DROP CONSTRAINT idempotency_key_pkey;
ALTER TABLE idempotency_key ADD PRIMARY KEY(event_id, program_id);
ALTER TABLE idempotency_key ADD COLUMN rule_versions TEXT;
ALTER TABLE idempotency_key ADD COLUMN evaluation TEXT;
UPDATE idempotency_key SET evaluation=pending_request WHERE pending_request IS NOT NULL;

-- Historical skips and interrupted lookups are indistinguishable. Never fan them out automatically.
UPDATE earn_event_log e SET resolution=CASE
    WHEN EXISTS (SELECT 1 FROM idempotency_key k WHERE k.event_id=e.event_id) THEN 'TARGETS'
    ELSE 'LEGACY_REVIEW' END;
