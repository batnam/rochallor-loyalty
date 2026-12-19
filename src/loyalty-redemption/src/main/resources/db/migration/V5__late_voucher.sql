-- First confirmed delivery after value was released. Retain the saga as the case identity.
ALTER TABLE redemption_saga ADD COLUMN late_delivery_at TIMESTAMPTZ;
CREATE INDEX idx_late_delivery ON redemption_saga(saga_id) WHERE late_delivery_at IS NOT NULL;
