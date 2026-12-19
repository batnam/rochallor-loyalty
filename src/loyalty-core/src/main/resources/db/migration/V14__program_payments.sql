-- Keep v1 event identifiers intact. An event can now have one receipt per target program.
ALTER TABLE point_ledger ALTER COLUMN source_ref TYPE VARCHAR(320);
ALTER TABLE payment_grant ADD COLUMN program_id BIGINT;
UPDATE payment_grant g SET program_id=p.program_id FROM payment_earn p WHERE p.event_id=g.event_id;
ALTER TABLE payment_grant ALTER COLUMN program_id SET NOT NULL;
ALTER TABLE payment_grant DROP CONSTRAINT payment_grant_event_id_fkey;
ALTER TABLE payment_earn DROP CONSTRAINT payment_earn_pkey;
ALTER TABLE payment_earn ADD PRIMARY KEY (event_id, program_id);
ALTER TABLE payment_grant ADD FOREIGN KEY (event_id, program_id) REFERENCES payment_earn(event_id, program_id);

-- The original refund stays WAITING until all frozen targets have a result.
CREATE TABLE payment_refund_target (
    refund_id BIGINT NOT NULL REFERENCES payment_refund(id),
    program_id BIGINT NOT NULL,
    member_id BIGINT NOT NULL REFERENCES member(member_id),
    status VARCHAR(16) NOT NULL,
    reason VARCHAR(48),
    resolved_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (refund_id, program_id)
);
INSERT INTO payment_refund_target(refund_id,program_id,member_id,status,reason,resolved_at)
SELECT r.id,p.program_id,p.member_id,r.status,r.reason,coalesce(r.resolved_at,r.created_at)
  FROM payment_refund r JOIN payment_earn p ON p.event_id=r.original_id WHERE r.status<>'WAITING';
