-- Keep the original request and revision when another price is approved.
ALTER TABLE reward ADD COLUMN activation_receipts JSONB NOT NULL DEFAULT '{}';
UPDATE reward SET activation_receipts = jsonb_build_object(activation_request_id::text, reward_revision)
 WHERE activation_request_id IS NOT NULL;
