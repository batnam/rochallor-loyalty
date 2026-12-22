-- A redelivered closure must not close a membership again after reverification.
CREATE TABLE member_closure_receipt (
    event_id TEXT PRIMARY KEY,
    customer_id BIGINT NOT NULL,
    occurred_at TIMESTAMPTZ
);

-- A review identifies a posted entry. Only a separate, human-proposed adjustment can change points.
ALTER TABLE approval_request DROP CONSTRAINT approval_target;
ALTER TABLE approval_request ADD CONSTRAINT approval_target CHECK (
    (request_type = 'ADJUSTMENT' AND member_id IS NOT NULL AND target_id IS NULL)
    OR (request_type IN ('RULE_ACTIVATION', 'REWARD_CHANGE', 'FACT_UPGRADE', 'EXPIRY_CHANGE')
        AND member_id IS NULL AND target_id IS NOT NULL)
    OR (request_type = 'CLOSURE_REVIEW' AND member_id IS NOT NULL AND target_id IS NOT NULL
        AND requested_by IS NULL AND status IN ('REVIEW', 'APPLIED'))
);
CREATE UNIQUE INDEX one_closure_review_per_earn ON approval_request(target_id)
    WHERE request_type = 'CLOSURE_REVIEW';
ALTER TABLE approval_request ADD COLUMN closure_review_id BIGINT REFERENCES approval_request(approval_request_id);
CREATE UNIQUE INDEX one_closure_adjustment ON approval_request(closure_review_id)
    WHERE closure_review_id IS NOT NULL AND status <> 'REJECTED';

-- Detect overlap with a later refund or expiry without counting ordinary adjustments.
CREATE VIEW closure_debit AS
    SELECT a.target_id AS entry_id, least(l.qualifying_delta, 0) AS qualifying_delta
    FROM approval_request a JOIN point_ledger l ON l.entry_id = a.ledger_entry_id
    WHERE a.request_type = 'CLOSURE_REVIEW' AND a.status = 'APPLIED'
      AND (l.qualifying_delta < 0 OR l.redeemable_delta < 0);

CREATE VIEW late_closure_earn AS
    SELECT l.member_id, l.program_id, l.entry_id, l.occurred_at, c.closed_from
    FROM late_member_closure c
    JOIN point_ledger l ON l.member_id = c.member_id AND l.occurred_at BETWEEN c.closed_from AND c.recorded_at
    JOIN member m ON m.member_id = l.member_id AND m.program_id = l.program_id
    WHERE l.entry_type = 'Earned' AND (l.qualifying_delta > 0 OR l.redeemable_delta > 0);

-- Both writers hold the Member lock. Whichever commits second sees the other record.
CREATE FUNCTION review_late_closure() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    earned BIGINT;
    closed TIMESTAMPTZ;
BEGIN
    IF TG_TABLE_NAME = 'point_ledger' THEN
        earned := NEW.entry_id;
    ELSE
        closed := NEW.closed_from;
    END IF;
    INSERT INTO approval_request(member_id, program_id, target_id, request_type, status, reason)
    SELECT member_id, program_id, entry_id, 'CLOSURE_REVIEW', 'REVIEW',
           'Earned at ' || occurred_at || ' after closure effective ' || closed_from
    FROM late_closure_earn
    WHERE member_id = NEW.member_id AND (earned IS NULL OR entry_id = earned)
      AND (closed IS NULL OR closed_from = closed)
    ON CONFLICT DO NOTHING;
    RETURN NEW;
END $$;

CREATE TRIGGER review_existing_earn AFTER INSERT ON late_member_closure
    FOR EACH ROW EXECUTE FUNCTION review_late_closure();
CREATE TRIGGER review_delayed_earn AFTER INSERT ON point_ledger
    FOR EACH ROW WHEN (NEW.entry_type = 'Earned') EXECUTE FUNCTION review_late_closure();

INSERT INTO approval_request(member_id, program_id, target_id, request_type, status, reason)
SELECT member_id, program_id, entry_id, 'CLOSURE_REVIEW', 'REVIEW',
       'Earned at ' || occurred_at || ' after closure effective ' || closed_from
FROM late_closure_earn
ON CONFLICT DO NOTHING;
