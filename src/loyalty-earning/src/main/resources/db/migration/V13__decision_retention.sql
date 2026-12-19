-- A minimum hold on decision evidence. Elapsing the hold never schedules deletion.
ALTER TABLE policy_decision ADD COLUMN retain_until TIMESTAMPTZ;

CREATE FUNCTION enforce_decision_retention() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.retain_until > clock_timestamp() AND
        (TG_OP = 'DELETE' OR NEW.retain_until IS NULL OR NEW.retain_until < OLD.retain_until) THEN
        RAISE EXCEPTION 'policy decision retention period has not elapsed';
    END IF;
    IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER policy_decision_retention BEFORE DELETE OR UPDATE OF retain_until ON policy_decision
FOR EACH ROW EXECUTE FUNCTION enforce_decision_retention();
