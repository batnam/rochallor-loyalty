-- The webhook and Core accept voucher codes of up to 256 characters.
ALTER TABLE redemption_saga ALTER COLUMN external_ref TYPE varchar(256);
ALTER TABLE voucher_workflow ALTER COLUMN voucher_code TYPE varchar(256);

-- A callback can precede the HTTP response that supplies its partner reference.
CREATE TABLE voucher_inbox (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    external_ref TEXT NOT NULL,
    issued BOOLEAN NOT NULL,
    voucher_code TEXT,
    received_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    saga_id BIGINT REFERENCES redemption_saga(saga_id)
);
CREATE UNIQUE INDEX voucher_inbox_evidence ON voucher_inbox(external_ref, issued, voucher_code) NULLS NOT DISTINCT;
CREATE INDEX voucher_inbox_pending ON voucher_inbox(external_ref) WHERE saga_id IS NULL;
CREATE INDEX voucher_inbox_matched ON voucher_inbox(saga_id) WHERE issued;
CREATE INDEX voucher_reservation_due ON redemption_saga(updated_at)
    WHERE reward_type_code='THIRD_PARTY_VOUCHER' AND status='RESERVED';
