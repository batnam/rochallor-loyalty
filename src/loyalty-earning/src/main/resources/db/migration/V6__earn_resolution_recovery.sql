ALTER TABLE earn_event_log ADD COLUMN target_snapshot TEXT;
ALTER TABLE earn_event_log ADD COLUMN next_resolution TIMESTAMPTZ;
UPDATE earn_event_log SET next_resolution=now() WHERE resolution IS NULL;
ALTER TABLE earn_event_log ALTER COLUMN next_resolution SET DEFAULT now() + interval '30 seconds';
CREATE INDEX unresolved_sources ON earn_event_log(next_resolution)
    WHERE resolution IS NULL OR resolution='PLANNED';
