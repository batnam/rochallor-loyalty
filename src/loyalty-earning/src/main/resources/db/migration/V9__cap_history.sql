-- Keep the last available balance off the live index after the window closes.
CREATE TABLE cap_history (LIKE cap_counter INCLUDING DEFAULTS);
ALTER TABLE cap_history ADD PRIMARY KEY (program_id, rule_id, member_id, window_key);

CREATE FUNCTION restore_cap_window() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE prior BIGINT;
BEGIN
    IF NEW.expires_at IS NOT NULL THEN
        SELECT remaining INTO prior FROM cap_history
         WHERE program_id=NEW.program_id AND rule_id=NEW.rule_id
           AND member_id=NEW.member_id AND window_key=NEW.window_key;
        IF FOUND THEN NEW.remaining := LEAST(NEW.remaining, prior); END IF;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER resume_cap BEFORE INSERT ON cap_counter FOR EACH ROW EXECUTE FUNCTION restore_cap_window();
