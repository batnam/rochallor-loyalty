-- Older sagas have no recoverable bank order. Never fabricate a new order for a replay.
ALTER TABLE redemption_saga
    ADD COLUMN order_id UUID UNIQUE,
    ADD COLUMN customer_id BIGINT,
    ADD COLUMN account_tag VARCHAR(64),
    ADD COLUMN reward_revision INT,
    ADD COLUMN payout_amount BIGINT,
    ADD COLUMN payout_currency VARCHAR(8),
    ADD COLUMN payout_decision VARCHAR(16),
    ADD COLUMN payment_ref VARCHAR(255),
    ADD COLUMN check_count INT,
    ADD COLUMN next_check TIMESTAMPTZ,
    ADD CONSTRAINT cashback_snapshot CHECK (order_id IS NULL OR (
        reward_type_code = 'CASHBACK' AND customer_id IS NOT NULL AND account_tag IS NOT NULL
        AND reward_revision IS NOT NULL AND payout_amount IS NOT NULL AND payout_amount > 0
        AND payout_currency IS NOT NULL AND check_count IS NOT NULL));
CREATE INDEX idx_cashback_due ON redemption_saga(next_check) WHERE next_check IS NOT NULL;
