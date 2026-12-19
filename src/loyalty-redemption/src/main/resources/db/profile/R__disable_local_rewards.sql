-- Only the two unchanged local samples, and only on a catalogue with no redemption history.
UPDATE reward SET status='ARCHIVED'
WHERE program_id=1 AND status='ACTIVE' AND reward_revision=1
  AND NOT EXISTS (SELECT 1 FROM redemption_saga)
  AND ((reward_id=1 AND name='VND 50,000 Cashback' AND point_cost=5000
        AND fulfillment_params='{"amount":50000,"currency":"VND"}'::jsonb)
    OR (reward_id=2 AND name='Coffee Voucher' AND point_cost=3000
        AND fulfillment_params='{"sku":"COFFEE-REGULAR"}'::jsonb));
