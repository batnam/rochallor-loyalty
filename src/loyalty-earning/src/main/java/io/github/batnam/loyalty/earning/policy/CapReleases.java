package io.github.batnam.loyalty.earning.policy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.batnam.loyalty.earning.caps.CapService;
import io.github.batnam.loyalty.earning.rule.SourceCapConfig;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

@Service
public class CapReleases {
    private record Release(String eventId, String eventType, int schemaVersion, String originalEventId,
                           long programId, long memberId, String sourceRef, long points, Instant occurredAt) {}

    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final CapService caps;

    public CapReleases(JdbcTemplate db, ObjectMapper mapper, CapService caps) {
        this.db = db;
        this.mapper = mapper;
        this.caps = caps;
    }

    @KafkaListener(topics = "loyalty.ledger.cap_released.v1")
    @Transactional
    public void receive(String message) throws JsonProcessingException {
        var release = mapper.readValue(message, Release.class);
        if (release.schemaVersion() != 1 || !"CapReleased".equals(release.eventType()) || release.points() <= 0)
            throw new IllegalArgumentException("invalid cap release");
        var grant = db.queryForMap("""
                select g.occurred_at, g.source_cap::text as cap from returnable_grant g
                  join policy_decision d using(event_id,program_id)
                where g.source_ref=? and g.event_id=? and g.program_id=? and d.member_id=? and d.state in ('APPLIED','WAITING_FACTS')
                for update of g
                """, release.sourceRef(), release.originalEventId(), release.programId(), release.memberId());
        if (db.update("insert into cap_release values(?,?,?) on conflict do nothing",
                release.eventId(), release.sourceRef(), release.points()) == 0) {
            if (!Boolean.TRUE.equals(db.queryForObject("""
                    select source_ref=? and points=? from cap_release where release_id=?
                    """, Boolean.class, release.sourceRef(), release.points(), release.eventId())))
                throw new IllegalArgumentException("conflicting cap release");
            return;
        }
        db.update("update returnable_grant set returned=returned+? where source_ref=?", release.points(), release.sourceRef());
        if (grant.get("cap") != null) {
            var cap = mapper.readValue((String) grant.get("cap"), SourceCapConfig.class);
            caps.restoreSource(release.programId(), release.memberId(), cap, release.points(),
                    ((java.sql.Timestamp) grant.get("occurred_at")).toInstant());
        }
    }
}
