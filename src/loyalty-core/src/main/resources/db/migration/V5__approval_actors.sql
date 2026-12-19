ALTER TABLE approval_request
    ADD COLUMN requested_by VARCHAR(128),
    ADD COLUMN decided_by VARCHAR(128);
