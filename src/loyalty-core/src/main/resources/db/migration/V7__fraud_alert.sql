-- Member-scoped read model of the Bridge's customer-scoped alert stream.
CREATE TABLE fraud_alert (
    alert_id      BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_id      TEXT NOT NULL,
    member_id     BIGINT NOT NULL REFERENCES member(member_id),
    anomaly_type  TEXT NOT NULL,
    observed_rate DOUBLE PRECISION NOT NULL,
    threshold     DOUBLE PRECISION NOT NULL,
    detected_at   TIMESTAMPTZ NOT NULL,
    UNIQUE (event_id, member_id)
);
