-- An immutable observation per membership or tier transition. Never infer a past tier
-- for existing rows. Their pre-upgrade awards and reversals keep using stored receipts.
CREATE TABLE membership_history (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    member_id BIGINT NOT NULL REFERENCES member(member_id),
    observed_at TIMESTAMPTZ NOT NULL,
    legacy_baseline BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(16) NOT NULL,
    tier_code VARCHAR(32)
);
CREATE INDEX membership_as_of ON membership_history(member_id, observed_at DESC, id DESC);

INSERT INTO membership_history(member_id, observed_at, legacy_baseline, status, tier_code)
SELECT member_id, statement_timestamp(), true, status, current_tier_code FROM member;

CREATE FUNCTION capture_membership_history() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' OR OLD.status IS DISTINCT FROM NEW.status
            OR OLD.current_tier_code IS DISTINCT FROM NEW.current_tier_code THEN
        INSERT INTO membership_history(member_id, observed_at, status, tier_code)
        VALUES (NEW.member_id, clock_timestamp(), NEW.status, NEW.current_tier_code);
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER observe_membership AFTER INSERT OR UPDATE OF status, current_tier_code
    ON member FOR EACH ROW EXECUTE FUNCTION capture_membership_history();
