-- Version 1 keeps its inclusive end date. Version 2 pins a release per program/source.
ALTER TABLE earning_rule ADD COLUMN policy_epoch BIGINT;
CREATE UNIQUE INDEX released_policy_start ON earning_rule(program_id, earn_source_id, effective_from)
    WHERE policy_epoch IS NOT NULL;

-- Consumption is independent of rule revisions. An explicit reset starts a fresh epoch.
CREATE TABLE policy_decision (
    event_id TEXT NOT NULL,
    program_id BIGINT NOT NULL,
    member_id BIGINT NOT NULL,
    rule_id BIGINT NOT NULL REFERENCES earning_rule ON DELETE CASCADE,
    epoch BIGINT NOT NULL,
    period TEXT NOT NULL,
    facts JSONB NOT NULL,
    result JSONB NOT NULL,
    state TEXT NOT NULL,
    evaluated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY(event_id,program_id)
);
CREATE INDEX policy_period_usage ON policy_decision (program_id,member_id,epoch,period);
CREATE TABLE policy_fact (
    program_id BIGINT NOT NULL,
    customer_id BIGINT NOT NULL,
    source TEXT NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    fields JSONB NOT NULL,
    PRIMARY KEY(program_id,customer_id,source,observed_at)
);
