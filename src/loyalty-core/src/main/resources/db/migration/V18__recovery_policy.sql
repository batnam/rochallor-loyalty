ALTER TABLE payment_grant
    ADD COLUMN floor_qualifying BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN floor_redeemable BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN restore_cap BOOLEAN NOT NULL DEFAULT false;

CREATE TABLE recovery_shortfall (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    refund_id BIGINT NOT NULL REFERENCES payment_refund(id),
    entry_id BIGINT NOT NULL REFERENCES payment_grant(entry_id),
    qualifying BIGINT NOT NULL CHECK (qualifying >= 0),
    redeemable BIGINT NOT NULL CHECK (redeemable >= 0),
    UNIQUE(refund_id,entry_id),
    CHECK (qualifying > 0 OR redeemable > 0)
);
