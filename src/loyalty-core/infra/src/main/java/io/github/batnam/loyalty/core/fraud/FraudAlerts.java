package io.github.batnam.loyalty.core.fraud;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;

@Repository
public class FraudAlerts {
    private final JdbcTemplate jdbc;

    public FraudAlerts(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Event(String eventId, long customerId, String anomalyType, double observedRate,
                        double threshold, Instant detectedAt) {}

    public record Alert(long alertId, long programId, String programCode, long memberId, String anomalyType,
                        double observedRate, double threshold, Instant detectedAt) {}

    public void record(Event e) {
        jdbc.update("""
                INSERT INTO fraud_alert (event_id, member_id, anomaly_type, observed_rate, threshold, detected_at)
                SELECT ?, member_id, ?, ?, ?, ? FROM member WHERE customer_id = ?
                ON CONFLICT (event_id, member_id) DO NOTHING
                """, e.eventId(), e.anomalyType(), e.observedRate(), e.threshold(),
                java.sql.Timestamp.from(e.detectedAt()), e.customerId());
    }

    public List<Alert> list(Long programId, long before, int limit) {
        return jdbc.query("""
                SELECT a.alert_id, p.program_id, p.program_code, a.member_id, a.anomaly_type,
                       a.observed_rate, a.threshold, a.detected_at
                  FROM fraud_alert a JOIN member m ON a.member_id = m.member_id
                  JOIN program p ON p.program_id = m.program_id
                 WHERE p.program_id = coalesce(?, p.program_id) AND a.alert_id < ?
                 ORDER BY a.alert_id DESC LIMIT ?
                """, (rs, row) -> new Alert(rs.getLong("alert_id"), rs.getLong("program_id"),
                rs.getString("program_code"), rs.getLong("member_id"), rs.getString("anomaly_type"),
                rs.getDouble("observed_rate"), rs.getDouble("threshold"),
                rs.getObject("detected_at", OffsetDateTime.class).toInstant()), programId, before, limit);
    }
}
