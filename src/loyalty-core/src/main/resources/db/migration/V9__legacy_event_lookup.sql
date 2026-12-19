-- Check legacy event ownership on the earn path even when no new rules fired.
CREATE INDEX idx_ledger_earned_event ON point_ledger ((regexp_replace(source_ref, ':[^:]+$', '')))
    WHERE entry_type = 'Earned' AND source_ref LIKE '%:%';
