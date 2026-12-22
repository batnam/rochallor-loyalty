-- Hold the original drawing parameters until Campaign acknowledges the final outcome.
ALTER TABLE redemption_saga ADD COLUMN drawing_params text;
CREATE INDEX pending_drawing_delivery ON redemption_saga(updated_at, saga_id) WHERE drawing_params IS NOT NULL;
