-- Existing orders keep the original v1 wire units. Only new minor-unit orders use v2.
ALTER TABLE redemption_saga ADD COLUMN payout_in_minor_units BOOLEAN;
