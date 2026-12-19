-- A legacy pending draft needs resubmission before a bank can attest to its version.
ALTER TABLE approval_request ADD COLUMN target_version INTEGER;
CREATE INDEX approval_recovery ON approval_request(updated_at) WHERE status='APPLYING';
