-- Optional per-deployment route for RULE_ACTIVATION. No route means the existing BEP flow.
CREATE TABLE rule_workflow_route (
    bank text NOT NULL, program_id bigint NOT NULL, mode text NOT NULL, owner text NOT NULL,
    definition_version integer NOT NULL CHECK (definition_version > 0),
    PRIMARY KEY (bank,program_id)
);

-- Transactional outbox. The approval row supplies the authoritative decision, even if it arrives first.
CREATE TABLE rule_workflow (
    request_id bigint PRIMARY KEY REFERENCES approval_request ON DELETE CASCADE,
    bank text NOT NULL, program_id bigint NOT NULL, mode text NOT NULL, owner text NOT NULL,
    definition_id text NOT NULL, definition_version integer NOT NULL,
    business_key uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    event_id uuid NOT NULL UNIQUE DEFAULT gen_random_uuid(),
    instance_id text, step_execution text, state text NOT NULL DEFAULT 'QUEUED',
    next_check timestamptz NOT NULL DEFAULT now(), opened_at timestamptz NOT NULL DEFAULT now(),
    last_error text, completed_at timestamptz, UNIQUE(owner,instance_id)
);
CREATE INDEX rule_workflow_due ON rule_workflow(next_check) WHERE state NOT IN ('MATCHED','REVIEW');
