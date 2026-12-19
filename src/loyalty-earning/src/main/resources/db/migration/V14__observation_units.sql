-- Older observations have no evidence of a unit. Only unitless mappings may read them.
ALTER TABLE policy_fact ADD COLUMN units JSONB NOT NULL DEFAULT '{}';
